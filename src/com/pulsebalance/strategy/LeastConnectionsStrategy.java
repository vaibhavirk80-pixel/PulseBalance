package com.pulsebalance.strategy;

import com.pulsebalance.model.BackendNode;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

public class LeastConnectionsStrategy implements LoadBalancingStrategy {
    private final AtomicInteger tieBreaker = new AtomicInteger(0);

    @Override
    public String name() {
        return "LEAST_CONNECTIONS";
    }

    @Override
    public BackendNode select(List<BackendNode> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        int size = candidates.size();
        int start = Math.floorMod(tieBreaker.getAndIncrement(), size);
        BackendNode best = null;
        int minConns = Integer.MAX_VALUE;

        for (int i = 0; i < size; i++) {
            BackendNode node = candidates.get((start + i) % size);
            int conns = node.getActiveConnections();
            if (conns < minConns) {
                minConns = conns;
                best = node;
            }
        }
        return best;
    }
}