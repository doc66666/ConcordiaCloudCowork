package com.concordia.cloudcowork.core.shared.exception;

import org.springframework.dao.DataAccessException;

public class MessageSentButDatabaseWriteFailException extends DataAccessException {
    public MessageSentButDatabaseWriteFailException() {
        super("MQ received the event but database failed when we tried to record");
    }
}
