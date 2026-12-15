package com.pulsebalance.strategy;

import com.pulsebalance.model.BackendNode;
import java.util.List;

public interface LoadBalancingStrategy {
    String name();

    BackendNode select(List<BackendNode> candidates);
}