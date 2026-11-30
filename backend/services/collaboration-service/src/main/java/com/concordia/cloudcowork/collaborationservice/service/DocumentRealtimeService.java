package com.concordia.cloudcowork.collaborationservice.service;

import io.netty.channel.Channel;
import java.util.concurrent.*;
import java.util.function.Supplier;

public interface DocumentRealtimeService {
    DocumentContentService content();
    <T> CompletableFuture<T> work(Supplier<T> action);
    <T> CompletableFuture<T> write(int payloadBytes, Supplier<T> action);
    void register(long documentId,long snapshotSeq,String generation,Channel channel);
    void unregister(long documentId,Channel channel);
    static Throwable unwrap(Throwable error) {
        while((error instanceof CompletionException || error instanceof ExecutionException) && error.getCause()!=null)
            error=error.getCause();
        return error;
    }
}
