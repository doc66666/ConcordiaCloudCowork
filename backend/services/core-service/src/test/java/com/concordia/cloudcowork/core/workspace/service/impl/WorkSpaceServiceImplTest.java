package com.concordia.cloudcowork.core.workspace.service.impl;

import static com.concordia.cloudcowork.core.shared.cache.ReferenceDataTestSupport.references;

import com.concordia.cloudcowork.core.workspace.exception.InvalidWorkspaceListRequestException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceForbiddenException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceNotFoundException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceVersionConflictException;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMapper;
import com.concordia.cloudcowork.core.workspace.model.dto.CreateWorkspaceRequestDto;
import com.concordia.cloudcowork.core.workspace.model.dto.UpdateWorkspaceRequestDto;
import com.concordia.cloudcowork.core.workspace.model.entity.Workspace;
import com.concordia.cloudcowork.core.workspace.model.entity.WorkspaceMember;
import com.concordia.cloudcowork.core.workspace.model.enums.WorkspaceMemberStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WorkSpaceServiceImplTest {

    @Mock
    private WorkspaceMapper mapper;
    @Mock private com.concordia.cloudcowork.core.shared.mapper.PermissionOutboxMapper outbox;

    private WorkSpaceServiceImpl service;

    @BeforeEach
    void setUp() {
        org.mockito.Mockito.lenient().when(outbox.insert(any())).thenReturn(1);
        org.mockito.Mockito.lenient().when(mapper.findPermissionVersion(anyLong())).thenReturn(2L);
        service = new WorkSpaceServiceImpl(mapper,
                Clock.fixed(Instant.parse("2026-09-25T00:00:00Z"), ZoneOffset.UTC), references(null, mapper, null, null), outbox);
    }

    @Test
    void createWorkspaceAlsoCreatesOwnerMembership() {
        when(mapper.insertWorkspace(any(Workspace.class))).thenAnswer(invocation -> {
            Workspace workspace = invocation.getArgument(0);
            workspace.setId(42L);
            return 1;
        });
        when(mapper.insertMember(any(WorkspaceMember.class))).thenReturn(1);

        Workspace result = service.createWorkspace(7L,
                new CreateWorkspaceRequestDto("  Graduation project  ", "Project documents"));

        ArgumentCaptor<Workspace> workspaceCaptor = ArgumentCaptor.forClass(Workspace.class);
        ArgumentCaptor<WorkspaceMember> memberCaptor = ArgumentCaptor.forClass(WorkspaceMember.class);
        verify(mapper).insertWorkspace(workspaceCaptor.capture());
        verify(mapper).insertMember(memberCaptor.capture());

        Workspace insertedWorkspace = workspaceCaptor.getValue();
        WorkspaceMember insertedMember = memberCaptor.getValue();
        assertThat(insertedWorkspace.getName()).isEqualTo("Graduation project");
        assertThat(insertedWorkspace.getOwnerUserId()).isEqualTo(7L);
        assertThat(insertedWorkspace.getStatus()).isEqualTo("ACTIVE");
        assertThat(insertedMember.getWorkspaceId()).isEqualTo(42L);
        assertThat(insertedMember.getUserId()).isEqualTo(7L);
        assertThat(insertedMember.getRole()).isEqualTo("OWNER");
        assertThat(insertedMember.getStatus()).isEqualTo(WorkspaceMemberStatus.ACTIVE);
        assertThat(result).isSameAs(insertedWorkspace);
        assertThat(result.getCurrentUserRole()).isEqualTo("OWNER");
    }

    @Test
    void contentEditingAllowsOwnerAdminAndEditorWithoutAcquiringLock() {
        for (String role : List.of("OWNER", "ADMIN", "EDITOR")) {
            Workspace workspace = new Workspace();
            workspace.setCurrentUserRole(role);
            when(mapper.findVisibleById(42L, 7L)).thenReturn(Optional.of(workspace));
            assertThat(service.requireEditableWorkspace(7L, 42L)).isSameAs(workspace);
        }
        verify(mapper, never()).lockActiveWorkspace(anyLong());
    }

    @Test
    void contentEditingRejectsViewer() {
        Workspace workspace = new Workspace();
        workspace.setCurrentUserRole("VIEWER");
        when(mapper.findVisibleById(42L, 7L)).thenReturn(Optional.of(workspace));
        assertThatThrownBy(() -> service.requireEditableWorkspace(7L, 42L))
                .isInstanceOf(WorkspaceForbiddenException.class);
    }

    @Test
    void contentEditingHidesMissingOrInvisibleWorkspace() {
        when(mapper.findVisibleById(42L, 7L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.requireEditableWorkspace(7L, 42L))
                .isInstanceOf(WorkspaceNotFoundException.class);
    }

    @Test
    void createWorkspacePropagatesMembershipInsertFailure() {
        when(mapper.insertWorkspace(any(Workspace.class))).thenAnswer(invocation -> {
            Workspace workspace = invocation.getArgument(0);
            workspace.setId(42L);
            return 1;
        });
        when(mapper.insertMember(any(WorkspaceMember.class)))
                .thenThrow(new DataIntegrityViolationException("membership insert failed"));

        assertThatThrownBy(() -> service.createWorkspace(7L,
                new CreateWorkspaceRequestDto("Project", null)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void createWorkspaceHasTransactionBoundary() throws NoSuchMethodException {
        Method createMethod = WorkSpaceServiceImpl.class.getMethod(
                "createWorkspace", Long.class, CreateWorkspaceRequestDto.class);

        assertThat(createMethod.isAnnotationPresent(Transactional.class)
                || WorkSpaceServiceImpl.class.isAnnotationPresent(Transactional.class)).isTrue();
    }

    @Test
    void getWorkspaceDoesNotExposeNonMemberWorkspace() {
        when(mapper.findVisibleById(42L, 7L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.getWorkspace(7L, 42L))
                .isInstanceOf(WorkspaceNotFoundException.class);
    }

    @Test
    void listWorkspacesUsesCurrentUserMembership() {
        Workspace workspace = visibleWorkspace("VIEWER", 3L);
        when(mapper.findVisiblePage(7L, 20, 0)).thenReturn(List.of(workspace));

        assertThat(service.listWorkspaces(7L, 20, 0)).containsExactly(workspace);
        verify(mapper).findVisiblePage(7L, 20, 0);
    }

    @Test
    void listWorkspacesRejectsInvalidPageSizeBeforeQuery() {
        assertThatThrownBy(() -> service.listWorkspaces(7L, 101, 0))
                .isInstanceOf(InvalidWorkspaceListRequestException.class);
        verify(mapper, never()).findVisiblePage(anyLong(), anyInt(), anyInt());
    }

    @Test
    void updateWorkspacePassesExpectedVersionAndAdvancesItAfterSuccess() {
        Workspace workspace = visibleWorkspace("ADMIN", 3L);
        when(mapper.findVisibleById(42L, 7L)).thenReturn(Optional.of(workspace));
        when(mapper.updateWorkspace(eq(42L), eq(7L), eq("New name"),
                eq("New description"), eq(3L), any(Instant.class))).thenReturn(1);

        Workspace result = service.updateWorkspace(7L, 42L,
                new UpdateWorkspaceRequestDto("  New name  ", "  New description  ", 3L));

        assertThat(result.getName()).isEqualTo("New name");
        assertThat(result.getDescription()).isEqualTo("New description");
        assertThat(result.getRowVersion()).isEqualTo(4L);
        verify(mapper).updateWorkspace(42L, 7L, "New name", "New description", 3L,
                Instant.parse("2026-09-25T00:00:00Z"));
    }

    @Test
    void updateWorkspaceRejectsStaleVersionBeforeWrite() {
        when(mapper.findVisibleById(42L, 7L))
                .thenReturn(Optional.of(visibleWorkspace("OWNER", 4L)));

        assertThatThrownBy(() -> service.updateWorkspace(7L, 42L,
                new UpdateWorkspaceRequestDto("New name", null, 3L)))
                .isInstanceOf(WorkspaceVersionConflictException.class);
        verify(mapper, never()).updateWorkspace(anyLong(), anyLong(), anyString(),
                any(), anyLong(), any(Instant.class));
    }

    @Test
    void updateWorkspaceTreatsConcurrentVersionChangeAsConflict() {
        when(mapper.findVisibleById(42L, 7L))
                .thenReturn(Optional.of(visibleWorkspace("OWNER", 3L)));
        when(mapper.updateWorkspace(eq(42L), eq(7L), eq("New name"),
                any(), eq(3L), any(Instant.class))).thenReturn(0);

        assertThatThrownBy(() -> service.updateWorkspace(7L, 42L,
                new UpdateWorkspaceRequestDto("New name", null, 3L)))
                .isInstanceOf(WorkspaceVersionConflictException.class);
    }

    @Test
    void archiveWorkspaceRejectsAdminAndDoesNotWrite() {
        when(mapper.findVisibleById(42L, 7L))
                .thenReturn(Optional.of(visibleWorkspace("ADMIN", 3L)));

        assertThatThrownBy(() -> service.archiveWorkspace(7L, 42L))
                .isInstanceOf(WorkspaceForbiddenException.class);
        verify(mapper, never()).archiveWorkspace(anyLong(), anyLong(), any(Instant.class));
    }

    @Test
    void archiveWorkspaceAllowsOwner() {
        when(mapper.findVisibleById(42L, 7L))
                .thenReturn(Optional.of(visibleWorkspace("OWNER", 3L)));
        when(mapper.archiveWorkspace(42L, 7L, Instant.parse("2026-09-25T00:00:00Z")))
                .thenReturn(1);

        assertThat(service.archiveWorkspace(7L, 42L)).isTrue();
    }

    private Workspace visibleWorkspace(String role, Long rowVersion) {
        Workspace workspace = new Workspace();
        workspace.setId(42L);
        workspace.setName("Project");
        workspace.setOwnerUserId(7L);
        workspace.setStatus("ACTIVE");
        workspace.setCurrentUserRole(role);
        workspace.setRowVersion(rowVersion);
        return workspace;
    }
}
