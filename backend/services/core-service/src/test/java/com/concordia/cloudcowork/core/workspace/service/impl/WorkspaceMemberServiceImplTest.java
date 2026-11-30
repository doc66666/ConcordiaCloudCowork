package com.concordia.cloudcowork.core.workspace.service.impl;

import static com.concordia.cloudcowork.core.shared.cache.ReferenceDataTestSupport.references;

import com.concordia.cloudcowork.core.workspace.exception.InvalidMemberListRequestException;
import com.concordia.cloudcowork.core.workspace.exception.InvalidMemberRoleException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceForbiddenException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceMemberConflictException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceMemberNotFoundException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceNotFoundException;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMapper;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMemberMapper;
import com.concordia.cloudcowork.core.workspace.model.entity.Workspace;
import com.concordia.cloudcowork.core.workspace.model.entity.WorkspaceMember;
import com.concordia.cloudcowork.core.workspace.model.enums.WorkspaceMemberStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.ArgumentCaptor;
import com.concordia.cloudcowork.core.shared.mapper.PermissionOutboxMapper;
import com.concordia.cloudcowork.core.shared.model.entity.PermissionOutboxEvent;
import com.concordia.cloudcowork.core.shared.model.enums.PermissionEventType;
import static org.mockito.Mockito.lenient;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WorkspaceMemberServiceImplTest {
    private static final Instant NOW = Instant.parse("2026-09-26T00:00:00Z");

    @Mock
    private WorkspaceMemberMapper memberMapper;
    @Mock
    private WorkspaceMapper workspaceMapper;
    @Mock private PermissionOutboxMapper outbox;

    private WorkspaceMemberServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new WorkspaceMemberServiceImpl(
                memberMapper, workspaceMapper, Clock.fixed(NOW, ZoneOffset.UTC), references(null, workspaceMapper, memberMapper, null), outbox);
        lenient().when(workspaceMapper.findPermissionVersion(42L)).thenReturn(8L);
        lenient().when(outbox.insert(any())).thenReturn(1);
    }

    @Test
    void activeViewerCanListMembers() {
        allowVisible("VIEWER");
        WorkspaceMember member = member(8L, "EDITOR", WorkspaceMemberStatus.ACTIVE);
        when(memberMapper.findPage(42L, 20, 0)).thenReturn(List.of(member));

        assertThat(service.listMembers(7L, 42L, 20, 0)).containsExactly(member);
        verify(memberMapper).findPage(42L, 20, 0);
    }

    @Test
    void listRejectsInvalidPaginationBeforeQuery() {
        assertThatThrownBy(() -> service.listMembers(7L, 42L, 101, 0))
                .isInstanceOf(InvalidMemberListRequestException.class);
        verifyNoInteractions(memberMapper, workspaceMapper);
    }

    @Test
    void nonMemberCannotReadMemberList() {
        when(workspaceMapper.findVisibleById(42L, 7L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.listMembers(7L, 42L, 20, 0))
                .isInstanceOf(WorkspaceNotFoundException.class);
        verifyNoInteractions(memberMapper);
    }

    @Test
    void formerMemberIsNotReturnedByDetailEndpoint() {
        allowVisible("VIEWER");
        when(memberMapper.findByWorkspaceAndUser(42L, 8L))
                .thenReturn(Optional.of(member(8L, "EDITOR", WorkspaceMemberStatus.LEFT)));

        assertThatThrownBy(() -> service.getMember(7L, 42L, 8L))
                .isInstanceOf(WorkspaceMemberNotFoundException.class);
    }

    @Test
    void ownerCanPromoteEditorAndBothPermissionVersionsAdvance() {
        allowManager("OWNER");
        WorkspaceMember target = member(8L, "EDITOR", WorkspaceMemberStatus.ACTIVE);
        when(memberMapper.findByWorkspaceAndUser(42L, 8L)).thenReturn(Optional.of(target));
        when(memberMapper.updateRole(42L, 7L, 8L, "EDITOR", "ADMIN", NOW)).thenReturn(1);
        when(workspaceMapper.bumpPermissionVersion(42L, NOW)).thenReturn(1);

        WorkspaceMember updated = service.updateRole(7L, 42L, 8L, "ADMIN");

        assertThat(updated.getRole()).isEqualTo("ADMIN");
        assertThat(updated.getPermissionVersion()).isEqualTo(4L);
        assertThat(updated.getUpdatedAt()).isEqualTo(NOW);
        assertEvent(PermissionEventType.WORKSPACE_MEMBER_ROLE_CHANGED);
        verify(memberMapper).updateRole(42L, 7L, 8L, "EDITOR", "ADMIN", NOW);
        verify(workspaceMapper).bumpPermissionVersion(42L, NOW);
    }

    @Test
    void unchangedRoleDoesNotAdvanceVersions() {
        allowManager("OWNER");
        WorkspaceMember target = member(8L, "EDITOR", WorkspaceMemberStatus.ACTIVE);
        when(memberMapper.findByWorkspaceAndUser(42L, 8L)).thenReturn(Optional.of(target));

        assertThat(service.updateRole(7L, 42L, 8L, "EDITOR")).isSameAs(target);
        assertThat(target.getPermissionVersion()).isEqualTo(3L);
        verifyNoInteractions(outbox);
        verify(memberMapper, never()).updateRole(anyLong(), anyLong(), anyLong(), any(), any(), any());
        verify(workspaceMapper, never()).bumpPermissionVersion(anyLong(), any());
    }

    @Test
    void adminCannotGrantAdminRole() {
        allowManager("ADMIN");
        when(memberMapper.findByWorkspaceAndUser(42L, 8L))
                .thenReturn(Optional.of(member(8L, "EDITOR", WorkspaceMemberStatus.ACTIVE)));

        assertThatThrownBy(() -> service.updateRole(7L, 42L, 8L, "ADMIN"))
                .isInstanceOf(WorkspaceForbiddenException.class);
        verify(workspaceMapper, never()).bumpPermissionVersion(anyLong(), any());
    }

    @Test
    void adminCannotChangeAnotherAdmin() {
        allowManager("ADMIN");
        when(memberMapper.findByWorkspaceAndUser(42L, 8L))
                .thenReturn(Optional.of(member(8L, "ADMIN", WorkspaceMemberStatus.ACTIVE)));

        assertThatThrownBy(() -> service.updateRole(7L, 42L, 8L, "EDITOR"))
                .isInstanceOf(WorkspaceForbiddenException.class);
        verify(workspaceMapper, never()).bumpPermissionVersion(anyLong(), any());
    }

    @Test
    void formerMemberRoleIsNotExposedThroughRoleUpdate() {
        allowManager("ADMIN");
        when(memberMapper.findByWorkspaceAndUser(42L, 8L))
                .thenReturn(Optional.of(member(8L, "ADMIN", WorkspaceMemberStatus.LEFT)));

        assertThatThrownBy(() -> service.updateRole(7L, 42L, 8L, "EDITOR"))
                .isInstanceOf(WorkspaceMemberNotFoundException.class);
        verify(memberMapper, never()).updateRole(anyLong(), anyLong(), anyLong(), any(), any(), any());
    }

    @Test
    void ownerCannotBeDemotedThroughMemberRoleEndpoint() {
        allowManager("OWNER");
        when(memberMapper.findByWorkspaceAndUser(42L, 7L))
                .thenReturn(Optional.of(member(7L, "OWNER", WorkspaceMemberStatus.ACTIVE)));

        assertThatThrownBy(() -> service.updateRole(7L, 42L, 7L, "EDITOR"))
                .isInstanceOf(WorkspaceForbiddenException.class);
        verify(workspaceMapper, never()).bumpPermissionVersion(anyLong(), any());
    }

    @Test
    void invalidRoleIsRejectedBeforeAnyDatabaseAccess() {
        assertThatThrownBy(() -> service.updateRole(7L, 42L, 8L, "OWNER"))
                .isInstanceOf(InvalidMemberRoleException.class);
        verifyNoInteractions(memberMapper, workspaceMapper);
    }

    @Test
    void viewerCannotManageMembers() {
        allowVisible("VIEWER");

        assertThatThrownBy(() -> service.removeMember(7L, 42L, 8L))
                .isInstanceOf(WorkspaceForbiddenException.class);
        verify(memberMapper, never()).markLeft(anyLong(), anyLong(), anyLong(), any(), any());
    }

    @Test
    void removingMemberMarksLeftAndAdvancesWorkspacePermissionVersion() {
        allowManager("OWNER");
        when(memberMapper.findByWorkspaceAndUser(42L, 8L))
                .thenReturn(Optional.of(member(8L, "EDITOR", WorkspaceMemberStatus.ACTIVE)));
        when(memberMapper.markLeft(42L, 7L, 8L, "EDITOR", NOW)).thenReturn(1);
        when(workspaceMapper.bumpPermissionVersion(42L, NOW)).thenReturn(1);

        assertThat(service.removeMember(7L, 42L, 8L)).isTrue();
        verify(memberMapper).markLeft(42L, 7L, 8L, "EDITOR", NOW);
        assertEvent(PermissionEventType.WORKSPACE_MEMBER_REMOVED);
        verify(workspaceMapper).bumpPermissionVersion(42L, NOW);
    }

    @Test
    void removingFormerMemberIsIdempotentWithoutVersionChange() {
        allowManager("OWNER");
        when(memberMapper.findByWorkspaceAndUser(42L, 8L))
                .thenReturn(Optional.of(member(8L, "EDITOR", WorkspaceMemberStatus.LEFT)));

        assertThat(service.removeMember(7L, 42L, 8L)).isTrue();
        verify(memberMapper, never()).markLeft(anyLong(), anyLong(), anyLong(), any(), any());
        verifyNoInteractions(outbox);
        verify(workspaceMapper, never()).bumpPermissionVersion(anyLong(), any());
    }

    @Test
    void ownerCannotRemoveSelf() {
        allowManager("OWNER");
        when(memberMapper.findByWorkspaceAndUser(42L, 7L))
                .thenReturn(Optional.of(member(7L, "OWNER", WorkspaceMemberStatus.ACTIVE)));

        assertThatThrownBy(() -> service.removeMember(7L, 42L, 7L))
                .isInstanceOf(WorkspaceForbiddenException.class);
        verify(workspaceMapper, never()).bumpPermissionVersion(anyLong(), any());
    }

    @Test
    void failedConditionalRoleUpdateDoesNotBumpWorkspaceVersion() {
        allowManager("OWNER");
        when(memberMapper.findByWorkspaceAndUser(42L, 8L))
                .thenReturn(Optional.of(member(8L, "EDITOR", WorkspaceMemberStatus.ACTIVE)));

        assertThatThrownBy(() -> service.updateRole(7L, 42L, 8L, "VIEWER"))
                .isInstanceOf(WorkspaceMemberConflictException.class);
        verify(workspaceMapper, never()).bumpPermissionVersion(anyLong(), any());
    }

    private void assertEvent(PermissionEventType type) {
        var captor = ArgumentCaptor.forClass(PermissionOutboxEvent.class);
        verify(outbox).insert(captor.capture());
        var event = captor.getValue();
        assertThat(event.getEventId()).isNotNull();
        assertThat(event.getEventType()).isEqualTo(type);
        assertThat(event.getWorkspaceId()).isEqualTo(42L);
        assertThat(event.getUserId()).isEqualTo(8L);
        assertThat(event.getWorkspacePermissionVersion()).isEqualTo(8L);
        assertThat(event.getCreatedAt()).isEqualTo(NOW);
    }

    private void allowVisible(String role) {
        when(workspaceMapper.findVisibleById(42L, 7L))
                .thenReturn(Optional.of(workspace(role)));
    }

    private void allowManager(String role) {
        allowVisible(role);
        when(workspaceMapper.lockActiveWorkspace(42L)).thenReturn(Optional.of(42L));
    }

    private Workspace workspace(String role) {
        Workspace workspace = new Workspace();
        workspace.setId(42L);
        workspace.setOwnerUserId(7L);
        workspace.setStatus("ACTIVE");
        workspace.setCurrentUserRole(role);
        return workspace;
    }

    private WorkspaceMember member(Long userId, String role, WorkspaceMemberStatus status) {
        WorkspaceMember member = new WorkspaceMember();
        member.setId(100L + userId);
        member.setWorkspaceId(42L);
        member.setUserId(userId);
        member.setRole(role);
        member.setStatus(status);
        member.setPermissionVersion(3L);
        return member;
    }
}
