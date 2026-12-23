/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.glowroot.central;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

import com.google.common.base.Ticker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.glowroot.central.repo.AlertingDisabledDao;
import org.glowroot.central.repo.ConfigRepositoryImpl;
import org.glowroot.common.util.Clock;
import org.glowroot.common2.config.ImmutableCentralAdminGeneralConfig;
import org.glowroot.common2.repo.CassandraProfile;
import org.glowroot.common2.repo.ConfigRepository.AgentConfigNotFoundException;
import org.glowroot.common2.repo.util.AlertingService;
import org.glowroot.wire.api.model.AgentConfigOuterClass.AgentConfig.AlertConfig;
import org.glowroot.wire.api.model.AgentConfigOuterClass.AgentConfig.AlertConfig.AlertCondition;
import org.glowroot.wire.api.model.AgentConfigOuterClass.AgentConfig.AlertConfig.AlertCondition.HeartbeatCondition;
import org.glowroot.wire.api.model.AgentConfigOuterClass.AgentConfig.AlertConfig.AlertCondition.MetricCondition;

import static java.util.concurrent.TimeUnit.MINUTES;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class CentralAlertingServiceTest {

    private ConfigRepositoryImpl configRepository;
    private AlertingService alertingService;
    private HeartbeatAlertingService heartbeatAlertingService;
    private AlertingDisabledDao alertingDisabledDao;
    private CentralAlertingService centralAlertingService;

    @BeforeEach
    public void setUp() {
        configRepository = mock(ConfigRepositoryImpl.class);
        alertingService = mock(AlertingService.class);
        heartbeatAlertingService = mock(HeartbeatAlertingService.class);
        alertingDisabledDao = mock(AlertingDisabledDao.class);
        Clock clock = new Clock() {
            @Override
            public long currentTimeMillis() {
                return 10_000L;
            }
        };
        when(configRepository.getCentralAdminGeneralConfig()).thenReturn(
                CompletableFuture.completedFuture(
                        ImmutableCentralAdminGeneralConfig.builder().build()));
        when(alertingService.checkMetricAlert(anyString(), anyString(), anyString(), any(), any(),
                anyLong(), any())).thenReturn(CompletableFuture.completedFuture(null));
        when(heartbeatAlertingService.checkHeartbeatAlert(anyString(), anyString(), any(), any(),
                anyLong(), any())).thenReturn(CompletableFuture.completedFuture(null));

        centralAlertingService = new CentralAlertingService(configRepository, alertingService,
                heartbeatAlertingService, alertingDisabledDao, clock);
    }

    @AfterEach
    public void tearDown() throws Exception {
        centralAlertingService.close();
    }

    @Test
    public void skipsAlertingDisabledReadWhenNoMatchingAlertsConfigured() {
        AlertConfig gaugeAlert = AlertConfig.newBuilder()
                .setCondition(AlertCondition.newBuilder()
                        .setMetricCondition(MetricCondition.newBuilder()
                                .setMetric("gauge:java.lang:type=Memory:HeapMemoryUsage.used")
                                .setThreshold(1000)
                                .setTimePeriodSeconds(60)))
                .build();
        AlertConfig aggregateAlert = AlertConfig.newBuilder()
                .setCondition(AlertCondition.newBuilder()
                        .setMetricCondition(MetricCondition.newBuilder()
                                .setMetric("transaction:x-percentile")
                                .setTransactionType("Web")
                                .setThreshold(1000)
                                .setTimePeriodSeconds(60)))
                .build();

        when(configRepository.getAlertConfigsNonBlocking("agent-empty"))
                .thenReturn(CompletableFuture.completedFuture(Collections.emptyList()));
        when(configRepository.getAlertConfigsNonBlocking("agent-gauge-only"))
                .thenReturn(CompletableFuture.completedFuture(List.of(gaugeAlert)));
        when(configRepository.getAlertConfigsNonBlocking("agent-agg-only"))
                .thenReturn(CompletableFuture.completedFuture(List.of(aggregateAlert)));

        centralAlertingService.checkAggregateAlertsAsync(
                        "agent-empty", "agent-empty", 10_000L, CassandraProfile.collector)
                .toCompletableFuture().join();
        centralAlertingService.checkAggregateAlertsAsync(
                        "agent-gauge-only", "agent-gauge-only", 10_000L, CassandraProfile.collector)
                .toCompletableFuture().join();
        centralAlertingService.checkGaugeAndHeartbeatAlertsAsync(
                        "agent-agg-only", "agent-agg-only", 10_000L, CassandraProfile.collector)
                .toCompletableFuture().join();
        centralAlertingService.checkAggregateAndGaugeAndHeartbeatAlertsAsync(
                        "agent-empty", "agent-empty", 10_000L, CassandraProfile.rollup)
                .toCompletableFuture().join();

        verify(alertingDisabledDao, never()).getAlertingDisabledUntilTime(anyString(), any());
        verify(alertingService, never()).checkMetricAlert(anyString(), anyString(), anyString(),
                any(), any(), anyLong(), any());
        verify(heartbeatAlertingService, never()).checkHeartbeatAlert(anyString(), anyString(),
                any(), any(), anyLong(), any());
    }

    @Test
    public void checksAlertingDisabledAndSkipsAlertsWhenDisabled() {
        AlertConfig heartbeatAlert = AlertConfig.newBuilder()
                .setCondition(AlertCondition.newBuilder()
                        .setHeartbeatCondition(HeartbeatCondition.newBuilder()
                                .setTimePeriodSeconds(60)))
                .build();
        when(configRepository.getAlertConfigsNonBlocking("agent1"))
                .thenReturn(CompletableFuture.completedFuture(List.of(heartbeatAlert)));
        when(alertingDisabledDao.getAlertingDisabledUntilTime("agent1",
                CassandraProfile.collector))
                .thenReturn(CompletableFuture.completedFuture(20_000L));

        centralAlertingService.checkGaugeAndHeartbeatAlertsAsync(
                        "agent1", "agent1", 10_000L, CassandraProfile.collector)
                .toCompletableFuture().join();

        verify(alertingDisabledDao).getAlertingDisabledUntilTime("agent1",
                CassandraProfile.collector);
        verify(heartbeatAlertingService, never()).checkHeartbeatAlert(anyString(), anyString(),
                any(), any(), anyLong(), any());
    }

    @Test
    public void runsMatchingAlertWhenNotDisabled() {
        AlertConfig aggregateAlert = AlertConfig.newBuilder()
                .setCondition(AlertCondition.newBuilder()
                        .setMetricCondition(MetricCondition.newBuilder()
                                .setMetric("transaction:x-percentile")
                                .setTransactionType("Web")
                                .setThreshold(1000)
                                .setTimePeriodSeconds(60)))
                .build();
        when(configRepository.getAlertConfigsNonBlocking("agent1"))
                .thenReturn(CompletableFuture.completedFuture(List.of(aggregateAlert)));
        when(alertingDisabledDao.getAlertingDisabledUntilTime("agent1",
                CassandraProfile.collector))
                .thenReturn(CompletableFuture.completedFuture(null));

        centralAlertingService.checkAggregateAlertsAsync(
                        "agent1", "Agent 1", 10_000L, CassandraProfile.collector)
                .toCompletableFuture().join();

        verify(alertingDisabledDao).getAlertingDisabledUntilTime("agent1",
                CassandraProfile.collector);
        verify(alertingService).checkMetricAlert(anyString(), eq("agent1"), eq("Agent 1"),
                eq(aggregateAlert), eq(aggregateAlert.getCondition().getMetricCondition()),
                eq(10_000L), eq(CassandraProfile.collector));
    }

    @Test
    public void ignoresMissingAgentConfigGracefully() {
        when(configRepository.getAlertConfigsNonBlocking("missing"))
                .thenReturn(CompletableFuture.failedFuture(
                        new AgentConfigNotFoundException("missing")));

        centralAlertingService.checkAggregateAndGaugeAndHeartbeatAlertsAsync(
                        "missing", "missing", 10_000L, CassandraProfile.rollup)
                .toCompletableFuture().join();

        verify(alertingDisabledDao, never()).getAlertingDisabledUntilTime(anyString(), any());
    }

    @Test
    public void usesCentralClockForHeartbeatAlertEndTime() throws Exception {
        AlertConfig heartbeatAlert = AlertConfig.newBuilder()
                .setCondition(AlertCondition.newBuilder()
                        .setHeartbeatCondition(HeartbeatCondition.newBuilder()
                                .setTimePeriodSeconds(60)))
                .build();
        when(configRepository.getAlertConfigsNonBlocking("agent1"))
                .thenReturn(CompletableFuture.completedFuture(List.of(heartbeatAlert)));
        when(alertingDisabledDao.getAlertingDisabledUntilTime("agent1",
                CassandraProfile.collector))
                .thenReturn(CompletableFuture.completedFuture(null));

        AtomicLong nanos = new AtomicLong(0L);
        Ticker ticker = new Ticker() {
            @Override
            public long read() {
                return nanos.getAndSet(MINUTES.toNanos(5));
            }
        };
        Clock clock = new Clock() {
            @Override
            public long currentTimeMillis() {
                return 10_000L;
            }
        };
        CentralAlertingService service = new CentralAlertingService(configRepository,
                alertingService, heartbeatAlertingService, alertingDisabledDao, clock, ticker);
        try {
            service.checkGaugeAndHeartbeatAlertsAsync(
                            "agent1", "Agent 1", 9_500L, CassandraProfile.collector)
                    .toCompletableFuture().join();
        } finally {
            service.close();
        }

        verify(heartbeatAlertingService).checkHeartbeatAlert(eq("agent1"), eq("Agent 1"),
                eq(heartbeatAlert), eq(heartbeatAlert.getCondition().getHeartbeatCondition()),
                eq(10_000L), eq(CassandraProfile.collector));
    }
}
