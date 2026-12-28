package com.hybridpaymentgateway.ledger.web;

import com.hybridpaymentgateway.ledger.service.DashboardMetricsService;
import com.hybridpaymentgateway.ledger.web.dto.DashboardMetricsResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class DashboardController {

    private final DashboardMetricsService metrics;

    public DashboardController(DashboardMetricsService metrics) {
        this.metrics = metrics;
    }

    @GetMapping("/v1/metrics/dashboard")
    public DashboardMetricsResponse dashboard() {
        return metrics.snapshot();
    }
}