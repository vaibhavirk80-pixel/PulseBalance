package com.pulsebalance.core;

import com.pulsebalance.model.EventEntry;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicLong;

public class EventLog {
    private static final int MAX_ENTRIES = 500;
    private final AtomicLong idSeq = new AtomicLong(0);
    private final Deque<EventEntry> entries = new ConcurrentLinkedDeque<>();

    public void log(String level, String category, String message) {
        EventEntry entry = new EventEntry(
                idSeq.incrementAndGet(),
                System.currentTimeMillis(),
                level.toUpperCase(Locale.ROOT),
                category.toUpperCase(Locale.ROOT),
                message
        );
        entries.addFirst(entry);
        while (entries.size() > MAX_ENTRIES) {
            entries.pollLast();
        }
    }

    public void info(String category, String message) {
        log("INFO", category, message);
    }

    public void warn(String category, String message) {
        log("WARN", category, message);
    }

    public void error(String category, String message) {
        log("ERROR", category, message);
    }

    public List<EventEntry> query(String levelFilter, String categoryFilter, String search, int limit) {
        int cappedLimit = Math.max(1, Math.min(limit, MAX_ENTRIES));
        String lvl = levelFilter == null ? "" : levelFilter.trim().toUpperCase(Locale.ROOT);
        String cat = categoryFilter == null ? "" : categoryFilter.trim().toUpperCase(Locale.ROOT);
        String q = search == null ? "" : search.trim().toLowerCase(Locale.ROOT);

        List<EventEntry> result = new ArrayList<>(Math.min(cappedLimit, entries.size()));
        for (EventEntry e : entries) {
            if (!lvl.isEmpty() && !lvl.equals("ALL") && !e.level().equals(lvl)) {
                continue;
            }
            if (!cat.isEmpty() && !cat.equals("ALL") && !e.category().equals(cat)) {
                continue;
            }
            if (!q.isEmpty() && !e.message().toLowerCase(Locale.ROOT).contains(q)
                    && !e.category().toLowerCase(Locale.ROOT).contains(q)) {
                continue;
            }
            result.add(e);
            if (result.size() >= cappedLimit) {
                break;
            }
        }
        return result;
    }
}