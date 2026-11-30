-- sender_id=0 is reserved for a validated internal recovery card, never a user.
ALTER TABLE chat_message DROP CONSTRAINT chat_message_sender_id_check;
ALTER TABLE chat_message ADD CONSTRAINT chat_message_sender_id_check CHECK (
    sender_id > 0 OR (sender_id = 0 AND COALESCE(
        body->>'type' = 'card' AND body->>'kind' = 'document_recovery'
        AND body->>'schemaVersion' = '1', false))
);
