package com.pulsebalance.strategy;

import com.pulsebalance.model.BackendNode;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

public class RoundRobinStrategy implements LoadBalancingStrategy {
    private final AtomicInteger counter = new AtomicInteger(0);

    @Override
    public String name() {
        return "ROUND_ROBIN";
    }

    @Override
    public BackendNode select(List<BackendNode> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        int idx = Math.floorMod(counter.getAndIncrement(), candidates.size());
        return candidates.get(idx);
    }
}