package com.concordia.cloudcowork.collaborationservice.service;

/** A wakeup hint only. Readers must still obtain ordered data from the durable log. */
public record DocumentUpdateAvailable(long documentId) { }
