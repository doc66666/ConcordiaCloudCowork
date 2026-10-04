package com.concordia.cloudcowork.core.document;

import com.concordia.cloudcowork.core.document.controller.DocumentController;
import com.concordia.cloudcowork.core.document.exception.DocumentAlreadyExistedException;
import com.concordia.cloudcowork.core.document.exception.DocumentParentNotFolderException;
import com.concordia.cloudcowork.core.document.exception.DocumentParentNotFoundException;
import com.concordia.cloudcowork.core.document.exception.InvalidDocumentRequestException;
import com.concordia.cloudcowork.core.document.exception.DocumentNotFoundException;
import com.concordia.cloudcowork.core.document.exception.DocumentVersionConflictException;
import com.concordia.cloudcowork.core.document.exception.DocumentMoveInvalidTargetException;
import com.concordia.cloudcowork.core.document.exception.DocumentDeleteLimitExceededException;
import com.concordia.cloudcowork.core.document.handler.DocumentExceptionHandler;
import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.document.model.enums.DocumentNodeType;
import com.concordia.cloudcowork.core.document.service.DocumentService;
import com.concordia.cloudcowork.core.shared.exception.GlobalExceptionHandler;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceForbiddenException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceNotFoundException;
import com.concordia.cloudcowork.core.workspace.handler.WorkspaceExceptionHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.concurrent.TimeUnit;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Controller/validation/advice checks, not a replacement for JWT filter-chain integration tests. */
class DocumentControllerTest {
    private final DocumentService service = mock(DocumentService.class);
    private final RedissonClient redisson = mock(RedissonClient.class);
    private final RLock lock = mock(RLock.class);
    private MockMvc mvc;
    private final String url = "/api/v1/workspaces/7/nodes";
    private final String validBody = "{\"parentId\":null,\"name\":\"notes\",\"type\":\"DOCUMENT\"}";

    @BeforeEach
    void setUp() throws InterruptedException {
        Jwt jwt = Jwt.withTokenValue("test").header("alg", "RS256").subject("8").build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
        when(redisson.getLock("ccw:workspace:7:tree:lock")).thenReturn(lock);
        when(lock.tryLock(1000L, TimeUnit.MILLISECONDS)).thenReturn(true);
        mvc = MockMvcBuilders.standaloneSetup(new DocumentController(service, redisson, 1000L))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .setControllerAdvice(new DocumentExceptionHandler(), new WorkspaceExceptionHandler(), new GlobalExceptionHandler())
                .build();
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
        Thread.interrupted();
    }

    @Test
    void deletesAndReturnsBooleanUnderTreeLock() throws Exception {
        when(service.deleteNode(8L, 7L, 10L, 0L)).thenReturn(true);
        mvc.perform(delete(url + "/10").param("rowVersion", "0"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data").value(true));
        var order = inOrder(lock, service);
        order.verify(lock).tryLock(1000, TimeUnit.MILLISECONDS);
        order.verify(service).deleteNode(8L, 7L, 10L, 0L);
        order.verify(lock).unlock();
    }

    @Test
    void missingAndMalformedDeleteVersionDoNotAcquireLock() throws Exception {
        mvc.perform(delete(url + "/10")).andExpect(status().isBadRequest());
        mvc.perform(delete(url + "/10").param("rowVersion", "invalid")).andExpect(status().isBadRequest());
        verifyNoInteractions(service, redisson, lock);
    }

    @Test
    void deleteMapsErrorsAndAlwaysReleasesAcquiredLock() throws Exception {
        RuntimeException[] errors = {new WorkspaceForbiddenException(), new WorkspaceNotFoundException(),
                new DocumentNotFoundException(), new DocumentVersionConflictException(),
                new DocumentDeleteLimitExceededException(1000), new InvalidDocumentRequestException(),
                new DataIntegrityViolationException("test database failure")};
        int[] statuses = {403, 404, 404, 409, 409, 400, 500};
        String[] codes = {"WORKSPACE_FORBIDDEN", "WORKSPACE_NOT_FOUND", "DOCUMENT_NOT_FOUND",
                "DOCUMENT_VERSION_CONFLICT", "DOCUMENT_DELETE_LIMIT_EXCEEDED", "INVALID_DOCUMENT_REQUEST", "DATABASE_ERROR"};
        for (int i = 0; i < errors.length; i++) {
            clearInvocations(lock, service);
            doThrow(errors[i]).when(service).deleteNode(8L, 7L, 10L, 0L);
            mvc.perform(delete(url + "/10").param("rowVersion", "0"))
                    .andExpect(status().is(statuses[i])).andExpect(jsonPath("$.code").value(codes[i]));
            var order = inOrder(lock, service);
            order.verify(lock).tryLock(1000, TimeUnit.MILLISECONDS);
            order.verify(service).deleteNode(8L, 7L, 10L, 0L);
            order.verify(lock).unlock();
        }
    }

    @Test
    void deleteLockFailuresDoNotReachServiceAndUnlockFailurePreservesSuccess() throws Exception {
        when(lock.tryLock(1000, TimeUnit.MILLISECONDS)).thenReturn(false);
        mvc.perform(delete(url + "/10").param("rowVersion", "0")).andExpect(status().isConflict());
        when(lock.tryLock(1000, TimeUnit.MILLISECONDS)).thenThrow(new RedisException("test unavailable"));
        mvc.perform(delete(url + "/10").param("rowVersion", "0")).andExpect(status().isServiceUnavailable());
        verifyNoInteractions(service);
        verify(lock, never()).unlock();
        doReturn(true).when(lock).tryLock(1000, TimeUnit.MILLISECONDS);
        when(service.deleteNode(8L, 7L, 10L, 0L)).thenReturn(true);
        doThrow(new RedisException("test release failure")).when(lock).unlock();
        mvc.perform(delete(url + "/10").param("rowVersion", "0"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").value(true));
    }

    @Test
    void movesAndWrapsUpdatedNodeUnderTreeLock() throws Exception {
        DocumentNode node = new DocumentNode();
        node.setId(10L);
        node.setParentId(20L);
        node.setPath("w7.n20.n10");
        node.setRowVersion(1L);
        when(service.moveNode(eq(8L), eq(7L), eq(10L), any())).thenReturn(node);
        mvc.perform(patch(url + "/10/parent").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetParentId\":20,\"rowVersion\":0}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.parentId").value(20))
                .andExpect(jsonPath("$.data.path").value("w7.n20.n10"))
                .andExpect(jsonPath("$.data.rowVersion").value(1));
        var order = inOrder(redisson, lock, service);
        order.verify(redisson).getLock("ccw:workspace:7:tree:lock");
        order.verify(lock).tryLock(1000, TimeUnit.MILLISECONDS);
        order.verify(service).moveNode(eq(8L), eq(7L), eq(10L), argThat(request ->
                request.getTargetParentId() == 20L && request.getRowVersion() == 0L));
        order.verify(lock).unlock();
    }

    @Test
    void nullAndOmittedMoveTargetBothMeanRoot() throws Exception {
        when(service.moveNode(eq(8L), eq(7L), eq(10L), any())).thenReturn(new DocumentNode());
        for (String body : new String[]{"{\"rowVersion\":0}", "{\"targetParentId\":null,\"rowVersion\":0}"}) {
            mvc.perform(patch(url + "/10/parent").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isOk());
        }
        verify(service, times(2)).moveNode(eq(8L), eq(7L), eq(10L),
                argThat(request -> request.getTargetParentId() == null && request.getRowVersion() == 0L));
        verify(lock, times(2)).unlock();
    }

    @Test
    void invalidMoveBodyDoesNotAcquireLock() throws Exception {
        for (String body : new String[]{"{}", "{\"targetParentId\":20}", "{\"rowVersion\":-1}",
                "{\"targetParentId\":0,\"rowVersion\":0}", "{\"targetParentId\":-1,\"rowVersion\":0}"}) {
            mvc.perform(patch(url + "/10/parent").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }
        verifyNoInteractions(service, redisson, lock);
    }

    @Test
    void moveMapsErrorsAndReleasesAcquiredLock() throws Exception {
        RuntimeException[] errors = {new WorkspaceForbiddenException(), new WorkspaceNotFoundException(),
                new DocumentNotFoundException(), new DocumentParentNotFoundException(),
                new DocumentParentNotFolderException(), new DocumentMoveInvalidTargetException(),
                new DocumentVersionConflictException(), new DocumentAlreadyExistedException(),
                new InvalidDocumentRequestException(), new DataIntegrityViolationException("test failure")};
        int[] statuses = {403, 404, 404, 404, 409, 409, 409, 409, 400, 500};
        String[] codes = {"WORKSPACE_FORBIDDEN", "WORKSPACE_NOT_FOUND", "DOCUMENT_NOT_FOUND",
                "DOCUMENT_PARENT_NOT_FOUND", "DOCUMENT_PARENT_NOT_FOLDER", "DOCUMENT_MOVE_INVALID_TARGET",
                "DOCUMENT_VERSION_CONFLICT", "DOCUMENT_ALREADY_EXISTED", "INVALID_DOCUMENT_REQUEST", "DATABASE_ERROR"};
        for (int i = 0; i < errors.length; i++) {
            clearInvocations(lock, service);
            doThrow(errors[i]).when(service).moveNode(eq(8L), eq(7L), eq(10L), any());
            mvc.perform(patch(url + "/10/parent").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"targetParentId\":20,\"rowVersion\":0}"))
                    .andExpect(status().is(statuses[i])).andExpect(jsonPath("$.code").value(codes[i]));
            var order = inOrder(lock, service);
            order.verify(lock).tryLock(1000, TimeUnit.MILLISECONDS);
            order.verify(service).moveNode(eq(8L), eq(7L), eq(10L), any());
            order.verify(lock).unlock();
        }
    }

    @Test
    void moveDoesNotWriteWhenLockIsBusyOrUnavailable() throws Exception {
        when(lock.tryLock(1000, TimeUnit.MILLISECONDS)).thenReturn(false);
        mvc.perform(patch(url + "/10/parent").contentType(MediaType.APPLICATION_JSON).content("{\"rowVersion\":0}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DOCUMENT_TREE_BUSY"));
        when(lock.tryLock(1000, TimeUnit.MILLISECONDS)).thenThrow(new RedisException("test unavailable"));
        mvc.perform(patch(url + "/10/parent").contentType(MediaType.APPLICATION_JSON).content("{\"rowVersion\":0}"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("DOCUMENT_LOCK_UNAVAILABLE"));
        verifyNoInteractions(service);
        verify(lock, never()).unlock();
    }

    @Test
    void renamesAndWrapsUpdatedNodeUnderTheSameTreeLock() throws Exception {
        DocumentNode node = new DocumentNode();
        node.setId(10L);
        node.setName("renamed");
        node.setPath("w7.n10");
        node.setRowVersion(1L);
        when(service.renameNode(eq(8L), eq(7L), eq(10L), any())).thenReturn(node);
        mvc.perform(patch(url + "/10/name").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"renamed\",\"rowVersion\":0}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.name").value("renamed"))
                .andExpect(jsonPath("$.data.rowVersion").value(1))
                .andExpect(jsonPath("$.data.path").value("w7.n10"));
        var order = inOrder(redisson, lock, service);
        order.verify(redisson).getLock("ccw:workspace:7:tree:lock");
        order.verify(lock).tryLock(1000, TimeUnit.MILLISECONDS);
        order.verify(service).renameNode(eq(8L), eq(7L), eq(10L), argThat(request ->
                "renamed".equals(request.getName()) && request.getRowVersion() == 0L));
        order.verify(lock).unlock();
    }

    @Test
    void invalidRenameBodyDoesNotAcquireLock() throws Exception {
        for (String body : new String[]{"{}", "{\"name\":\"ok\"}", "{\"rowVersion\":0}",
                "{\"name\":\" \",\"rowVersion\":0}", "{\"name\":\"ok\",\"rowVersion\":-1}",
                "{\"name\":\"" + "x".repeat(256) + "\",\"rowVersion\":0}"}) {
            mvc.perform(patch(url + "/10/name").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }
        verifyNoInteractions(service, redisson, lock);
    }

    @Test
    void renameMapsBusinessAndDatabaseErrorsAndAlwaysReleasesAcquiredLock() throws Exception {
        RuntimeException[] errors = {new WorkspaceForbiddenException(), new WorkspaceNotFoundException(),
                new DocumentNotFoundException(), new DocumentVersionConflictException(),
                new DocumentAlreadyExistedException(), new InvalidDocumentRequestException(),
                new DataIntegrityViolationException("test database failure")};
        int[] statuses = {403, 404, 404, 409, 409, 400, 500};
        String[] codes = {"WORKSPACE_FORBIDDEN", "WORKSPACE_NOT_FOUND", "DOCUMENT_NOT_FOUND",
                "DOCUMENT_VERSION_CONFLICT", "DOCUMENT_ALREADY_EXISTED", "INVALID_DOCUMENT_REQUEST", "DATABASE_ERROR"};
        for (int i = 0; i < errors.length; i++) {
            clearInvocations(redisson, lock, service);
            doThrow(errors[i]).when(service).renameNode(eq(8L), eq(7L), eq(10L), any());
            mvc.perform(patch(url + "/10/name").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"renamed\",\"rowVersion\":0}"))
                    .andExpect(status().is(statuses[i])).andExpect(jsonPath("$.code").value(codes[i]));
            var order = inOrder(lock, service);
            order.verify(lock).tryLock(1000, TimeUnit.MILLISECONDS);
            order.verify(service).renameNode(eq(8L), eq(7L), eq(10L), any());
            order.verify(lock).unlock();
        }
    }

    @Test
    void renameDoesNotWriteWhenLockIsBusyOrRedisUnavailable() throws Exception {
        when(lock.tryLock(1000, TimeUnit.MILLISECONDS)).thenReturn(false);
        mvc.perform(patch(url + "/10/name").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"renamed\",\"rowVersion\":0}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DOCUMENT_TREE_BUSY"));
        when(lock.tryLock(1000, TimeUnit.MILLISECONDS)).thenThrow(new RedisException("test unavailable"));
        mvc.perform(patch(url + "/10/name").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"renamed\",\"rowVersion\":0}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("DOCUMENT_LOCK_UNAVAILABLE"));
        verifyNoInteractions(service);
        verify(lock, never()).unlock();
    }

    @Test
    void renameReleaseFailurePreservesSuccessfulResult() throws Exception {
        when(service.renameNode(eq(8L), eq(7L), eq(10L), any())).thenReturn(new DocumentNode());
        doThrow(new RedisException("test release failure")).when(lock).unlock();
        mvc.perform(patch(url + "/10/name").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"renamed\",\"rowVersion\":0}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("OK"));
    }

    @Test
    void listsRootsUsingDefaultsWithoutRedisLock() throws Exception {
        DocumentNode node = new DocumentNode();
        node.setId(10L);
        node.setType(DocumentNodeType.FOLDER);
        when(service.listChildren(8L, 7L, null, 0, 50)).thenReturn(List.of(node));
        mvc.perform(get(url)).andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data[0].id").value(10))
                .andExpect(jsonPath("$.data[0].type").value("FOLDER"));
        verify(service).listChildren(8L, 7L, null, 0, 50);
        verifyNoInteractions(redisson, lock);
    }

    @Test
    void passesParentAndCursorAndReturnsEmptyArray() throws Exception {
        when(service.listChildren(8L, 7L, 20L, 30, 100)).thenReturn(List.of());
        mvc.perform(get(url).param("parentId", "20").param("afterId", "30").param("limit", "100"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data").isEmpty());
        verify(service).listChildren(8L, 7L, 20L, 30, 100);
        verifyNoInteractions(redisson, lock);
    }

    @Test
    void rejectsMalformedListParametersBeforeService() throws Exception {
        for (String parameter : new String[]{"parentId", "afterId", "limit"}) {
            mvc.perform(get(url).param(parameter, "not-a-number"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
        verifyNoInteractions(service, redisson, lock);
    }

    @Test
    void mapsListErrorsWithoutRedisLock() throws Exception {
        RuntimeException[] errors = {new WorkspaceNotFoundException(), new DocumentParentNotFoundException(),
                new DocumentParentNotFolderException(), new InvalidDocumentRequestException(),
                new DataIntegrityViolationException("test database failure")};
        int[] statuses = {404, 404, 409, 400, 500};
        String[] codes = {"WORKSPACE_NOT_FOUND", "DOCUMENT_PARENT_NOT_FOUND", "DOCUMENT_PARENT_NOT_FOLDER",
                "INVALID_DOCUMENT_REQUEST", "DATABASE_ERROR"};
        for (int i = 0; i < errors.length; i++) {
            doThrow(errors[i]).when(service).listChildren(8L, 7L, null, 0, 50);
            mvc.perform(get(url)).andExpect(status().is(statuses[i]))
                    .andExpect(jsonPath("$.code").value(codes[i]));
        }
        verifyNoInteractions(redisson, lock);
    }

    @Test
    void returnsCreatedAndWrappedNodeUsingAuthenticatedUser() throws Exception {
        DocumentNode node = new DocumentNode();
        node.setId(10L);
        node.setName("notes");
        node.setPath("w7.n10");
        node.setType(DocumentNodeType.DOCUMENT);
        when(service.createNode(eq(8L), eq(7L), any())).thenReturn(node);
        mvc.perform(post(url).contentType(MediaType.APPLICATION_JSON).content(validBody))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.path").value("w7.n10"))
                .andExpect(jsonPath("$.data.type").value("DOCUMENT"));
        var order = inOrder(redisson, lock, service);
        order.verify(redisson).getLock("ccw:workspace:7:tree:lock");
        order.verify(lock).tryLock(1000L, TimeUnit.MILLISECONDS);
        order.verify(service).createNode(eq(8L), eq(7L), any());
        order.verify(lock).unlock();
    }

    @Test
    void rejectsInvalidBodyBeforeService() throws Exception {
        for (String body : new String[]{"{}", "{\"name\":\" \" ,\"type\":\"FOLDER\"}",
                "{\"name\":\"ok\",\"type\":\"FILE\"}",
                "{\"name\":\"ok\",\"type\":\"FOLDER\",\"parentId\":0}",
                "{\"name\":\"" + "x".repeat(256) + "\",\"type\":\"FOLDER\"}"}) {
            mvc.perform(post(url).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(service);
        verifyNoInteractions(redisson, lock);
    }

    @Test
    void mapsBusinessAndDatabaseFailuresToExpectedStatus() throws Exception {
        RuntimeException[] errors = {new WorkspaceForbiddenException(), new WorkspaceNotFoundException(),
                new DocumentParentNotFoundException(), new DocumentParentNotFolderException(),
                new DocumentAlreadyExistedException(), new InvalidDocumentRequestException(),
                new DataIntegrityViolationException("test database failure")};
        int[] statuses = {403, 404, 404, 409, 409, 400, 500};
        String[] codes = {"WORKSPACE_FORBIDDEN", "WORKSPACE_NOT_FOUND", "DOCUMENT_PARENT_NOT_FOUND",
                "DOCUMENT_PARENT_NOT_FOLDER", "DOCUMENT_ALREADY_EXISTED", "INVALID_DOCUMENT_REQUEST", "DATABASE_ERROR"};
        for (int i = 0; i < errors.length; i++) {
            clearInvocations(redisson, lock, service);
            doThrow(errors[i]).when(service).createNode(eq(8L), eq(7L), any());
            mvc.perform(post(url).contentType(MediaType.APPLICATION_JSON).content(validBody))
                    .andExpect(status().is(statuses[i])).andExpect(jsonPath("$.code").value(codes[i]));
            var order = inOrder(lock, service);
            order.verify(lock).tryLock(1000L, TimeUnit.MILLISECONDS);
            order.verify(service).createNode(eq(8L), eq(7L), any());
            order.verify(lock).unlock();
        }
    }

    @Test
    void returnsConflictWhenBusyWithoutWritingOrUnlocking() throws Exception {
        when(lock.tryLock(1000L, TimeUnit.MILLISECONDS)).thenReturn(false);
        mvc.perform(post(url).contentType(MediaType.APPLICATION_JSON).content(validBody))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DOCUMENT_TREE_BUSY"));
        verifyNoInteractions(service);
        verify(lock, never()).unlock();
    }

    @Test
    void restoresInterruptAndDoesNotEnterBusiness() throws Exception {
        when(lock.tryLock(1000L, TimeUnit.MILLISECONDS)).thenThrow(new InterruptedException("test"));
        mvc.perform(post(url).contentType(MediaType.APPLICATION_JSON).content(validBody))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("DOCUMENT_LOCK_UNAVAILABLE"));
        assertTrue(Thread.currentThread().isInterrupted());
        verifyNoInteractions(service);
        verify(lock, never()).unlock();
    }

    @Test
    void failsClosedWhenRedisIsUnavailable() throws Exception {
        when(lock.tryLock(1000L, TimeUnit.MILLISECONDS)).thenThrow(new RedisException("test unavailable"));
        mvc.perform(post(url).contentType(MediaType.APPLICATION_JSON).content(validBody))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("DOCUMENT_LOCK_UNAVAILABLE"));
        verifyNoInteractions(service);
        verify(lock, never()).unlock();
    }

    @Test
    void releaseFailureDoesNotOverwriteCommittedSuccess() throws Exception {
        when(service.createNode(eq(8L), eq(7L), any())).thenReturn(new DocumentNode());
        doThrow(new RedisException("test release failure")).when(lock).unlock();
        mvc.perform(post(url).contentType(MediaType.APPLICATION_JSON).content(validBody))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.code").value("OK"));
    }

    @Test
    void releaseFailureDoesNotOverwriteOriginalBusinessError() throws Exception {
        doThrow(new WorkspaceForbiddenException()).when(service).createNode(eq(8L), eq(7L), any());
        doThrow(new RedisException("test release failure")).when(lock).unlock();
        mvc.perform(post(url).contentType(MediaType.APPLICATION_JSON).content(validBody))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("WORKSPACE_FORBIDDEN"));
    }

    @Test
    void lostOwnershipDoesNotOverwriteCommittedSuccess() throws Exception {
        when(service.createNode(eq(8L), eq(7L), any())).thenReturn(new DocumentNode());
        doThrow(new IllegalMonitorStateException("test lost ownership")).when(lock).unlock();
        mvc.perform(post(url).contentType(MediaType.APPLICATION_JSON).content(validBody))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.code").value("OK"));
    }
}
