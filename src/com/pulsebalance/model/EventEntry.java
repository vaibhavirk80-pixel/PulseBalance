package com.pulsebalance.model;

public record EventEntry(
        long id,
        long timestampMs,
        String level,
        String category,
        String message
) {
}