package com.walter.videodownloader;

import java.util.LinkedList;
import java.util.List;

public class Queue {
    public static final Object LOCK = new Object();
    private static final LinkedList<String> pending = new LinkedList<>();
    public static int total = 0;
    public static int doneCount = 0;
    public static int failedCount = 0;

    // Caller must hold LOCK. Returns true when a fresh queue was started.
    public static boolean addAllLocked(List<String> urls) {
        boolean fresh = pending.isEmpty() && !AppState.running;
        if (fresh) { total = 0; doneCount = 0; failedCount = 0; }
        pending.addAll(urls);
        total += urls.size();
        return fresh;
    }

    public static String poll() {
        synchronized (LOCK) {
            return pending.poll();
        }
    }

    public static java.util.List<String> snapshot() {
        synchronized (LOCK) {
            return new java.util.ArrayList<>(pending);
        }
    }

    public static int remaining() {
        synchronized (LOCK) {
            return pending.size();
        }
    }
}
