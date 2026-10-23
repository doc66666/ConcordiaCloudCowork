use crate::error::{AppError, Result};
use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use uuid::Uuid;

// IDs and sequence numbers are strings at the JSON boundary: JS numbers lose bigint precision.
#[derive(sqlx::FromRow, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Conversation {
    pub id: Uuid,
    pub kind: String,
    pub user_low: Option<i64>,
    pub user_high: Option<i64>,
    pub workspace_id: Option<i64>,
    pub last_seq: i64,
}
impl Conversation {
    pub fn view(&self, user: i64) -> Value {
        serde_json::json!({"id": self.id, "kind": self.kind,
            "peerId": self.user_low.zip(self.user_high).map(|(a,b)| if a == user {b} else {a}).map(|id| id.to_string()),
            "workspaceId": self.workspace_id.map(|id| id.to_string()), "lastSeq": self.last_seq.to_string()})
    }
}

#[derive(sqlx::FromRow, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Message {
    pub conversation_id: Uuid,
    pub seq: String,
    pub sender_id: String,
    pub client_message_id: Uuid,
    pub body: Value,
    pub created_at: DateTime<Utc>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct SendText {
    pub client_message_id: Uuid,
    pub text: String,
}
impl SendText {
    pub fn body(&self) -> Result<Value> {
        if self.text.trim().is_empty() || self.text.chars().count() > 4000 {
            return Err(AppError::invalid());
        }
        Ok(serde_json::json!({"type":"text", "text":self.text}))
    }
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct InvitationEvent {
    pub event_id: Uuid,
    pub r#type: String,
    pub invitation_id: Uuid,
    pub sender_id: String,
    pub recipient_id: String,
    pub workspace_id: String,
    pub workspace_name: String,
    pub expires_at: DateTime<Utc>,
}
impl InvitationEvent {
    pub fn validate(&self) -> Result<(i64, i64)> {
        let sender = positive_id(&self.sender_id)?;
        let recipient = positive_id(&self.recipient_id)?;
        positive_id(&self.workspace_id)?;
        if sender == recipient
            || self.r#type != "WORKSPACE_INVITATION_CREATED"
            || self.workspace_name.trim().is_empty()
            || self.workspace_name.chars().count() > 200
        {
            return Err(AppError::invalid());
        }
        Ok((sender, recipient))
    }
    pub fn card(&self) -> Value {
        serde_json::json!({"type":"card", "schemaVersion":1, "kind":"workspace_invitation",
            "data":{"invitationId":self.invitation_id, "workspaceId":self.workspace_id,
                "workspaceName":self.workspace_name, "recipientId":self.recipient_id, "expiresAt":self.expires_at},
            "actions":["ACCEPT_INVITATION", "DECLINE_INVITATION"]})
    }
}
pub fn positive_id(raw: &str) -> Result<i64> {
    raw.parse::<i64>()
        .ok()
        .filter(|id| *id > 0)
        .ok_or_else(AppError::invalid)
}

// Untagged preserves the exact typed serialization/hash of existing invitation events.
#[derive(Deserialize, Serialize)]
#[serde(untagged)]
pub enum InternalEvent {
    Invitation(InvitationEvent),
    Recovery(RecoveryEvent),
}
impl InternalEvent {
    pub fn id(&self) -> Uuid {
        match self {
            Self::Invitation(e) => e.event_id,
            Self::Recovery(e) => e.event_id,
        }
    }
    pub fn validate(&self) -> Result<()> {
        match self {
            Self::Invitation(e) => {
                e.validate()?;
            }
            Self::Recovery(e) => {
                positive_id(&e.workspace_id)?;
                positive_id(&e.document_id)?;
                if e.r#type != "DOCUMENT_RECOVERY_COMPLETED"
                    || e.event_id != e.recovery_id
                    || !matches!(e.status.as_str(), "DEGRADED" | "FAILED")
                {
                    return Err(AppError::invalid());
                }
            }
        }
        Ok(())
    }
}
#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct RecoveryEvent {
    pub event_id: Uuid,
    pub r#type: String,
    pub recovery_id: Uuid,
    pub document_id: String,
    pub workspace_id: String,
    pub status: String,
}
impl RecoveryEvent {
    pub fn card(&self) -> Value {
        serde_json::json!({"type":"card","schemaVersion":1,"kind":"document_recovery",
            "data":{"recoveryId":self.recovery_id,"documentId":self.document_id,
                "workspaceId":self.workspace_id,"status":self.status},"actions":[]})
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn recovery_contract_and_existing_invitation_hash_remain_stable() {
        let id = Uuid::new_v4();
        let raw = serde_json::json!({"eventId":id,"type":"DOCUMENT_RECOVERY_COMPLETED","recoveryId":id,
            "workspaceId":"7","documentId":"8","status":"FAILED"});
        let event: InternalEvent = serde_json::from_value(raw.clone()).unwrap();
        assert!(event.validate().is_ok());
        for (key, value) in [
            ("status", serde_json::json!("RESOLVED")),
            ("recoveryId", serde_json::json!(Uuid::new_v4())),
            ("documentId", serde_json::json!("0")),
            ("type", serde_json::json!("UNKNOWN")),
        ] {
            let mut bad = raw.clone();
            bad[key] = value;
            assert!(
                serde_json::from_value::<InternalEvent>(bad)
                    .unwrap()
                    .validate()
                    .is_err()
            );
        }
        let invitation = serde_json::json!({"eventId":id,"type":"WORKSPACE_INVITATION_CREATED","invitationId":Uuid::new_v4(),
            "senderId":"1","recipientId":"2","workspaceId":"7","workspaceName":"Test","expiresAt":"2027-01-01T00:00:00Z"});
        let old: InvitationEvent = serde_json::from_value(invitation.clone()).unwrap();
        let new: InternalEvent = serde_json::from_value(invitation).unwrap();
        assert_eq!(
            serde_json::to_vec(&old).unwrap(),
            serde_json::to_vec(&new).unwrap()
        );
    }
    #[test]
    fn text_is_bounded_and_never_a_card() {
        let mut text = SendText {
            client_message_id: Uuid::new_v4(),
            text: "<script>not executable</script>".into(),
        };
        assert_eq!(text.body().unwrap_or_default()["type"], "text");
        text.text = " ".into();
        assert!(text.body().is_err());
        text.text = "字".repeat(4001);
        assert!(text.body().is_err());
        assert!(serde_json::from_value::<SendText>(serde_json::json!({"clientMessageId":Uuid::new_v4(),"text":"x","body":{"type":"card"}})).is_err());
    }
    #[test]
    fn identifiers_do_not_accept_zero_or_overflow() {
        assert!(positive_id("9223372036854775807").is_ok());
        for value in ["0", "-1", "9223372036854775808", "xyz"] {
            assert!(positive_id(value).is_err());
        }
    }
}
