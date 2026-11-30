package com.concordia.cloudcowork.core.workspace.service.impl;

import static com.concordia.cloudcowork.core.shared.cache.ReferenceDataTestSupport.references;

import com.concordia.cloudcowork.core.identity.mapper.UserMapper;
import com.concordia.cloudcowork.core.identity.model.entity.User;
import com.concordia.cloudcowork.core.identity.model.enums.UserStatus;
import com.concordia.cloudcowork.core.shared.model.vo.ApiResponse;
import com.concordia.cloudcowork.core.workspace.exception.InviteeUnavailableException;
import com.concordia.cloudcowork.core.workspace.exception.InvitationNotFoundException;
import com.concordia.cloudcowork.core.workspace.exception.InvitationUnavailableException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceForbiddenException;
import com.concordia.cloudcowork.core.workspace.exception.InvitationConflictException;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceInvitationMapper;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMemberMapper;
import com.concordia.cloudcowork.core.workspace.model.dto.CreateInvitationRequestDto;
import com.concordia.cloudcowork.core.workspace.model.entity.WorkspaceInvitation;
import com.concordia.cloudcowork.core.workspace.model.entity.WorkspaceMember;
import com.concordia.cloudcowork.core.workspace.model.enums.WorkspaceInvitationStatus;
import com.concordia.cloudcowork.core.workspace.model.enums.WorkspaceMemberStatus;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMapper;
import com.concordia.cloudcowork.core.workspace.model.entity.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WorkspaceInvitationServiceImplTest {
    private static final Instant NOW = Instant.parse("2026-09-26T00:00:00Z");
    @Mock
    private UserMapper userMapper;
    @Mock
    private WorkspaceInvitationMapper invitationMapper;

    @Mock
    private WorkspaceMapper workspaceMapper;
    @Mock
    private WorkspaceMemberMapper memberMapper;
    @Mock
    private com.concordia.cloudcowork.core.chat.ChatDeliveryService chat;

    private WorkspaceInvitationServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new WorkspaceInvitationServiceImpl(
                invitationMapper, workspaceMapper, Clock.fixed(NOW, ZoneOffset.UTC),
                memberMapper, references(userMapper, workspaceMapper, memberMapper, null), chat);
    }

    @Test
    void createsInvitationForExistingActiveUser() {
        allowManager("OWNER");
        allowInvitee(UserStatus.ACTIVE);
        when(invitationMapper.insertInvitation(any(WorkspaceInvitation.class))).thenReturn(1);

        WorkspaceInvitation created = service.createInvitation(7L, 42L,
                new CreateInvitationRequestDto(" Alice@Example.com ", "EDITOR", 24));

        ArgumentCaptor<WorkspaceInvitation> inserted =
                ArgumentCaptor.forClass(WorkspaceInvitation.class);
        verify(invitationMapper).insertInvitation(inserted.capture());
        verify(chat).invitationCreated(created, "Test space");
        InOrder order = inOrder(invitationMapper);
        order.verify(invitationMapper).expirePendingForInvitee(42L, 8L, NOW);
        order.verify(invitationMapper).insertInvitation(any(WorkspaceInvitation.class));
        verify(userMapper).findByEmailNormalized("alice@example.com");

        assertThat(created).isSameAs(inserted.getValue());
        assertThat(created.getId()).isNotNull();
        assertThat(created.getInviteeUserId()).isEqualTo(8L);
        assertThat(created.getInvitedBy()).isEqualTo(7L);
        assertThat(created.getStatus()).isEqualTo(WorkspaceInvitationStatus.PENDING);
        assertThat(created.getExpiresAt()).isEqualTo(NOW.plusSeconds(24 * 3600));
    }

    @Test
    void deniesInvitationCreationForViewer() {
        allowManager("VIEWER");

        assertThatThrownBy(() -> service.createInvitation(7L, 42L,
                new CreateInvitationRequestDto("alice@example.com", "EDITOR", 24)))
                .isInstanceOf(WorkspaceForbiddenException.class);
        verify(invitationMapper, never()).insertInvitation(any());
    }

    @Test
    void rejectsActiveOrSuspendedMembership() {
        allowManager("ADMIN");
        allowInvitee(UserStatus.ACTIVE);
        when(invitationMapper.hasBlockingMembershipForUser(42L, 8L))
                .thenReturn(true);

        assertThatThrownBy(() -> service.createInvitation(7L, 42L,
                new CreateInvitationRequestDto("alice@example.com", "EDITOR", 24)))
                .isInstanceOf(InvitationConflictException.class);
        verify(invitationMapper, never()).insertInvitation(any());
    }

    @Test
    void formerMemberCanReceiveNewInvitation() {
        allowManager("OWNER");
        allowInvitee(UserStatus.ACTIVE);
        when(invitationMapper.insertInvitation(any(WorkspaceInvitation.class))).thenReturn(1);

        WorkspaceInvitation invitation = service.createInvitation(7L, 42L,
                new CreateInvitationRequestDto("alice@example.com", "EDITOR", 24));

        assertThat(invitation.getInviteeUserId()).isEqualTo(8L);
        verify(invitationMapper).hasBlockingMembershipForUser(42L, 8L);
        verify(invitationMapper).insertInvitation(any(WorkspaceInvitation.class));
    }

    @Test
    void adminCannotInviteAnotherAdmin() {
        allowManager("ADMIN");

        assertThatThrownBy(() -> service.createInvitation(7L, 42L,
                new CreateInvitationRequestDto("alice@example.com", "ADMIN", 24)))
                .isInstanceOf(WorkspaceForbiddenException.class);
        verify(userMapper, never()).findByEmailNormalized(any());
        verify(invitationMapper, never()).insertInvitation(any());
    }

    @Test
    void duplicatePendingInvitationIsConflict() {
        allowManager("OWNER");
        allowInvitee(UserStatus.ACTIVE);
        when(invitationMapper.insertInvitation(any(WorkspaceInvitation.class))).thenReturn(0);

        assertThatThrownBy(() -> service.createInvitation(7L, 42L,
                new CreateInvitationRequestDto("alice@example.com", "EDITOR", 24)))
                .isInstanceOf(InvitationConflictException.class);
    }

    @Test
    void rejectsUnknownInviteeBeforeCreatingInvitation() {
        allowManager("OWNER");
        when(userMapper.findByEmailNormalized("alice@example.com"))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.createInvitation(7L, 42L,
                new CreateInvitationRequestDto("alice@example.com", "EDITOR", 24)))
                .isInstanceOf(InviteeUnavailableException.class);
        verify(invitationMapper, never()).insertInvitation(any());
    }

    @Test
    void rejectsInactiveInviteeBeforeCreatingInvitation() {
        allowManager("OWNER");
        allowInvitee(UserStatus.DISABLED);

        assertThatThrownBy(() -> service.createInvitation(7L, 42L,
                new CreateInvitationRequestDto("alice@example.com", "EDITOR", 24)))
                .isInstanceOf(InviteeUnavailableException.class);
        verify(invitationMapper, never()).insertInvitation(any());
    }

    @Test
    void revokePendingInvitation() {
        allowManager("OWNER");
        WorkspaceInvitation invitation = pendingInvitation();
        when(invitationMapper.findById(42L, invitation.getId()))
                .thenReturn(Optional.of(invitation));
        when(invitationMapper.revokePending(42L, invitation.getId(), 7L, NOW))
                .thenReturn(1);

        assertThat(service.revokeInvitation(7L, 42L, invitation.getId())).isTrue();
    }

    @Test
    void repeatedRevokeIsIdempotent() {
        allowManager("OWNER");
        WorkspaceInvitation invitation = pendingInvitation();
        invitation.setStatus(WorkspaceInvitationStatus.REVOKED);
        when(invitationMapper.findById(42L, invitation.getId()))
                .thenReturn(Optional.of(invitation));

        assertThat(service.revokeInvitation(7L, 42L, invitation.getId())).isTrue();
        verify(invitationMapper, never()).revokePending(anyLong(), any(), anyLong(), any());
    }

    @Test
    void acceptedInvitationCannotBeRevoked() {
        allowManager("OWNER");
        WorkspaceInvitation invitation = pendingInvitation();
        invitation.setStatus(WorkspaceInvitationStatus.ACCEPTED);
        when(invitationMapper.findById(42L, invitation.getId()))
                .thenReturn(Optional.of(invitation));

        assertThatThrownBy(() -> service.revokeInvitation(7L, 42L, invitation.getId()))
                .isInstanceOf(InvitationConflictException.class);
    }

    @Test
    void invitationResponseContainsRecipientIdAndNoToken() throws Exception {
        WorkspaceInvitation invitation = pendingInvitation();
        ObjectMapper mapper = new ObjectMapper();

        String json = mapper.writeValueAsString(ApiResponse.ok(invitation));
        assertThat(json).contains("\"status\":\"PENDING\"", "\"inviteeUserId\":8");
        assertThat(json).doesNotContain("tokenHash", "acceptanceToken");
    }

    @Test
    void acceptsPendingInvitationAndCreatesMember() {
        WorkspaceInvitation invitation = pendingInvitation();
        allowPendingAcceptance();
        when(invitationMapper.findByInvitationId(invitation.getId()))
                .thenReturn(Optional.of(invitation));
        when(invitationMapper.acceptPending(invitation.getId(), 8L, NOW)).thenReturn(1);
        when(workspaceMapper.insertMember(any(WorkspaceMember.class))).thenReturn(1);
        when(workspaceMapper.bumpPermissionVersion(42L, NOW)).thenReturn(1);

        assertThat(service.acceptInvitation(8L, invitation.getId())).isTrue();

        ArgumentCaptor<WorkspaceMember> memberCaptor = ArgumentCaptor.forClass(WorkspaceMember.class);
        verify(workspaceMapper).insertMember(memberCaptor.capture());
        WorkspaceMember member = memberCaptor.getValue();
        assertThat(member.getWorkspaceId()).isEqualTo(42L);
        assertThat(member.getUserId()).isEqualTo(8L);
        assertThat(member.getRole()).isEqualTo("EDITOR");
        assertThat(member.getStatus()).isEqualTo(WorkspaceMemberStatus.ACTIVE);
        assertThat(member.getPermissionVersion()).isEqualTo(1L);
        assertThat(member.getJoinedAt()).isEqualTo(NOW);
        verify(workspaceMapper).bumpPermissionVersion(42L, NOW);
    }

    @Test
    void acceptsNewInvitationByReactivatingFormerMember() {
        WorkspaceInvitation invitation = pendingInvitation();
        allowPendingAcceptance();
        when(invitationMapper.findByInvitationId(invitation.getId()))
                .thenReturn(Optional.of(invitation));
        when(invitationMapper.acceptPending(invitation.getId(), 8L, NOW)).thenReturn(1);
        WorkspaceMember former = new WorkspaceMember();
        former.setStatus(WorkspaceMemberStatus.LEFT);
        when(memberMapper.findByWorkspaceAndUser(42L, 8L)).thenReturn(Optional.of(former));
        when(memberMapper.reactivateLeftMember(42L, 8L, "EDITOR", NOW)).thenReturn(1);
        when(workspaceMapper.bumpPermissionVersion(42L, NOW)).thenReturn(1);

        assertThat(service.acceptInvitation(8L, invitation.getId())).isTrue();
        verify(memberMapper).reactivateLeftMember(42L, 8L, "EDITOR", NOW);
        verify(workspaceMapper, never()).insertMember(any());
        verify(workspaceMapper).bumpPermissionVersion(42L, NOW);
    }

    @Test
    void wrongRecipientCannotAcceptInvitation() {
        WorkspaceInvitation invitation = pendingInvitation();
        when(invitationMapper.findByInvitationId(invitation.getId()))
                .thenReturn(Optional.of(invitation));

        assertThatThrownBy(() -> service.acceptInvitation(9L, invitation.getId()))
                .isInstanceOf(InvitationNotFoundException.class);
        verify(invitationMapper, never()).acceptPending(any(), anyLong(), any());
        verify(workspaceMapper, never()).insertMember(any());
    }

    @Test
    void missingInvitationCannotBeAccepted() {
        UUID invitationId = UUID.randomUUID();
        when(invitationMapper.findByInvitationId(invitationId))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.acceptInvitation(8L, invitationId))
                .isInstanceOf(InvitationNotFoundException.class);
        verify(workspaceMapper, never()).insertMember(any());
    }

    @Test
    void revokedInvitationCannotBeAccepted() {
        WorkspaceInvitation invitation = pendingInvitation();
        invitation.setStatus(WorkspaceInvitationStatus.REVOKED);
        when(invitationMapper.findByInvitationId(invitation.getId()))
                .thenReturn(Optional.of(invitation));

        assertThatThrownBy(() -> service.acceptInvitation(8L, invitation.getId()))
                .isInstanceOf(InvitationUnavailableException.class);
        verify(workspaceMapper, never()).insertMember(any());
    }

    @Test
    void expiredInvitationCannotBeAccepted() {
        WorkspaceInvitation invitation = pendingInvitation();
        invitation.setExpiresAt(NOW);
        when(invitationMapper.findByInvitationId(invitation.getId()))
                .thenReturn(Optional.of(invitation));

        assertThatThrownBy(() -> service.acceptInvitation(8L, invitation.getId()))
                .isInstanceOf(InvitationUnavailableException.class);
        verify(workspaceMapper, never()).insertMember(any());
    }

    @Test
    void conditionalUpdateRejectsUnavailableInvitationWithoutInsertingMember() {
        WorkspaceInvitation invitation = pendingInvitation();
        allowPendingAcceptance();
        when(invitationMapper.findByInvitationId(invitation.getId()))
                .thenReturn(Optional.of(invitation));
        when(invitationMapper.acceptPending(invitation.getId(), 8L, NOW)).thenReturn(0);

        assertThatThrownBy(() -> service.acceptInvitation(8L, invitation.getId()))
                .isInstanceOf(InvitationUnavailableException.class);
        verify(workspaceMapper, never()).insertMember(any());
        verify(workspaceMapper, never()).bumpPermissionVersion(anyLong(), any());
    }

    @Test
    void failureToBumpPermissionVersionRejectsAcceptance() {
        WorkspaceInvitation invitation = pendingInvitation();
        allowPendingAcceptance();
        when(invitationMapper.findByInvitationId(invitation.getId()))
                .thenReturn(Optional.of(invitation));
        when(invitationMapper.acceptPending(invitation.getId(), 8L, NOW)).thenReturn(1);
        when(workspaceMapper.insertMember(any(WorkspaceMember.class))).thenReturn(1);
        when(workspaceMapper.bumpPermissionVersion(42L, NOW)).thenReturn(0);

        assertThatThrownBy(() -> service.acceptInvitation(8L, invitation.getId()))
                .isInstanceOf(InvitationUnavailableException.class);
        verify(workspaceMapper).bumpPermissionVersion(42L, NOW);
    }

    @Test
    void alreadyAcceptedInvitationWithActiveMembershipIsIdempotent() {
        WorkspaceInvitation invitation = pendingInvitation();
        invitation.setStatus(WorkspaceInvitationStatus.ACCEPTED);
        when(invitationMapper.findByInvitationId(invitation.getId()))
                .thenReturn(Optional.of(invitation));
        when(invitationMapper.hasActiveMembershipForUser(42L, 8L)).thenReturn(true);

        assertThat(service.acceptInvitation(8L, invitation.getId())).isTrue();
        verify(invitationMapper, never()).acceptPending(any(), anyLong(), any());
        verify(workspaceMapper, never()).insertMember(any());
        verify(workspaceMapper, never()).bumpPermissionVersion(anyLong(), any());
    }

    @Test
    void alreadyAcceptedInvitationWithoutActiveMembershipIsUnavailable() {
        WorkspaceInvitation invitation = pendingInvitation();
        invitation.setStatus(WorkspaceInvitationStatus.ACCEPTED);
        when(invitationMapper.findByInvitationId(invitation.getId()))
                .thenReturn(Optional.of(invitation));

        assertThatThrownBy(() -> service.acceptInvitation(8L, invitation.getId()))
                .isInstanceOf(InvitationUnavailableException.class);
        verify(workspaceMapper, never()).insertMember(any());
    }

    @Test
    void concurrentAcceptanceCanReturnIdempotentSuccessAfterConditionalUpdateLoses() {
        WorkspaceInvitation pending = pendingInvitation();
        allowPendingAcceptance();
        WorkspaceInvitation accepted = pendingInvitation();
        accepted.setId(pending.getId());
        accepted.setStatus(WorkspaceInvitationStatus.ACCEPTED);
        when(invitationMapper.findByInvitationId(pending.getId()))
                .thenReturn(Optional.of(pending), Optional.of(accepted));
        when(invitationMapper.acceptPending(pending.getId(), 8L, NOW)).thenReturn(0);
        when(invitationMapper.hasActiveMembershipForUser(42L, 8L)).thenReturn(true);

        assertThat(service.acceptInvitation(8L, pending.getId())).isTrue();
        verify(workspaceMapper, never()).insertMember(any());
        verify(workspaceMapper, never()).bumpPermissionVersion(anyLong(), any());
    }

    @Test
    void declineIsRecipientOnlyAndIdempotent() {
        WorkspaceInvitation invitation = pendingInvitation();
        when(invitationMapper.findByInvitationId(invitation.getId())).thenReturn(Optional.of(invitation));
        assertThatThrownBy(() -> service.declineInvitation(99L, invitation.getId()))
                .isInstanceOf(InvitationNotFoundException.class);
        when(invitationMapper.declinePending(invitation.getId(), 8L, NOW)).thenReturn(1);
        assertThat(service.declineInvitation(8L, invitation.getId())).isTrue();
        invitation.setStatus(WorkspaceInvitationStatus.DECLINED);
        assertThat(service.declineInvitation(8L, invitation.getId())).isTrue();
        verify(invitationMapper).declinePending(invitation.getId(), 8L, NOW);
    }

    private void allowManager(String role) {
        Workspace workspace = new Workspace();
        workspace.setName("Test space");
        workspace.setId(42L);
        workspace.setCurrentUserRole(role);
        when(workspaceMapper.findVisibleById(42L, 7L)).thenReturn(Optional.of(workspace));
    }

    private void allowPendingAcceptance() {
        when(workspaceMapper.lockActiveWorkspace(42L)).thenReturn(Optional.of(42L));
    }

    private void allowInvitee(UserStatus status) {
        User user = new User();
        user.setId(8L);
        user.setEmailNormalized("alice@example.com");
        user.setStatus(status);
        when(userMapper.findByEmailNormalized("alice@example.com"))
                .thenReturn(Optional.of(user));
    }

    private WorkspaceInvitation pendingInvitation() {
        WorkspaceInvitation invitation = new WorkspaceInvitation();
        invitation.setId(UUID.randomUUID());
        invitation.setWorkspaceId(42L);
        invitation.setInviteeUserId(8L);
        invitation.setRole("EDITOR");
        invitation.setStatus(WorkspaceInvitationStatus.PENDING);
        invitation.setExpiresAt(NOW.plusSeconds(3600));
        invitation.setCreatedAt(NOW);
        return invitation;
    }
}
