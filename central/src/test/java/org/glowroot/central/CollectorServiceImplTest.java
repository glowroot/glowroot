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
import java.util.concurrent.CompletableFuture;

import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import org.glowroot.central.repo.ActiveAgentDao;
import org.glowroot.central.repo.AgentConfigDao;
import org.glowroot.central.repo.AgentDisplayDao;
import org.glowroot.central.repo.AggregateDao;
import org.glowroot.central.repo.EnvironmentDao;
import org.glowroot.central.repo.GaugeValueDao;
import org.glowroot.central.repo.HeartbeatDao;
import org.glowroot.central.repo.TraceDao;
import org.glowroot.central.repo.V09AgentRollupDao;
import org.glowroot.common.util.Clock;
import org.glowroot.common2.repo.CassandraProfile;
import org.glowroot.wire.api.model.AgentConfigOuterClass.AgentConfig;
import org.glowroot.wire.api.model.CollectorServiceOuterClass.AggregateResponseMessage;
import org.glowroot.wire.api.model.CollectorServiceOuterClass.GaugeValueMessage;
import org.glowroot.wire.api.model.CollectorServiceOuterClass.GaugeValueMessage.GaugeValue;
import org.glowroot.wire.api.model.CollectorServiceOuterClass.GaugeValueResponseMessage;
import org.glowroot.wire.api.model.CollectorServiceOuterClass.InitMessage.Environment;
import org.glowroot.wire.api.model.CollectorServiceOuterClass.OldAggregateMessage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class CollectorServiceImplTest {

    private AgentDisplayDao agentDisplayDao;
    private AgentConfigDao agentConfigDao;
    private EnvironmentDao environmentDao;
    private HeartbeatDao heartbeatDao;
    private AggregateDao aggregateDao;
    private GaugeValueDao gaugeValueDao;
    private CentralAlertingService centralAlertingService;
    private CollectorServiceImpl collectorService;

    @BeforeEach
    public void setUp() {
        agentDisplayDao = mock(AgentDisplayDao.class);
        agentConfigDao = mock(AgentConfigDao.class);
        ActiveAgentDao activeAgentDao = mock(ActiveAgentDao.class);
        environmentDao = mock(EnvironmentDao.class);
        heartbeatDao = mock(HeartbeatDao.class);
        aggregateDao = mock(AggregateDao.class);
        gaugeValueDao = mock(GaugeValueDao.class);
        TraceDao traceDao = mock(TraceDao.class);
        V09AgentRollupDao v09AgentRollupDao = mock(V09AgentRollupDao.class);
        GrpcCommon grpcCommon = new GrpcCommon(v09AgentRollupDao);
        centralAlertingService = mock(CentralAlertingService.class);
        Clock clock = new Clock() {
            @Override
            public long currentTimeMillis() {
                return 120_000L;
            }
        };

        when(agentDisplayDao.readFullDisplay(anyString()))
                .thenReturn(CompletableFuture.completedFuture("Agent Display"));
        when(aggregateDao.store(anyString(), anyLong(), anyList(), anyList()))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(gaugeValueDao.store(anyString(), anyList()))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(heartbeatDao.store(anyString()))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(centralAlertingService.checkAggregateAlertsAsync(anyString(), anyString(), anyLong(),
                any())).thenReturn(CompletableFuture.completedFuture(null));
        when(centralAlertingService.checkGaugeAndHeartbeatAlertsAsync(anyString(), anyString(),
                anyLong(), any())).thenReturn(CompletableFuture.completedFuture(null));

        collectorService = new CollectorServiceImpl(agentDisplayDao, agentConfigDao, activeAgentDao,
                environmentDao, heartbeatDao, aggregateDao, gaugeValueDao, traceDao,
                v09AgentRollupDao, grpcCommon, centralAlertingService, clock, "0.14.9");
    }

    @Test
    @SuppressWarnings("unchecked")
    public void collectGaugeValuesSkipsCheckForDeletedAlertsAndChecksResendInit() {
        when(agentConfigDao.readAsync("agent1"))
                .thenReturn(CompletableFuture.completedFuture(AgentConfig.getDefaultInstance()));
        when(environmentDao.read("agent1", CassandraProfile.collector))
                .thenReturn(CompletableFuture.completedFuture(Environment.getDefaultInstance()))
                .thenReturn(CompletableFuture.completedFuture(null));

        StreamObserver<GaugeValueResponseMessage> observer1 = mock(StreamObserver.class);
        GaugeValueMessage request = GaugeValueMessage.newBuilder()
                .setAgentId("agent1")
                .setPostV09(true)
                .addGaugeValue(GaugeValue.newBuilder()
                        .setGaugeName("java.lang:type=Memory:HeapMemoryUsage.used")
                        .setCaptureTime(120_000L)
                        .setValue(42.0))
                .build();

        collectorService.collectGaugeValues(request, observer1);

        ArgumentCaptor<GaugeValueResponseMessage> responseCaptor1 =
                ArgumentCaptor.forClass(GaugeValueResponseMessage.class);
        verify(observer1).onNext(responseCaptor1.capture());
        verify(observer1).onCompleted();
        assertThat(responseCaptor1.getValue().getResendInit()).isFalse();

        verify(centralAlertingService, never()).checkForDeletedAlerts(anyString(), any());
        verify(centralAlertingService).checkGaugeAndHeartbeatAlertsAsync(
                "agent1", "Agent Display", 120_000L, CassandraProfile.collector);

        StreamObserver<GaugeValueResponseMessage> observer2 = mock(StreamObserver.class);
        collectorService.collectGaugeValues(request, observer2);

        ArgumentCaptor<GaugeValueResponseMessage> responseCaptor2 =
                ArgumentCaptor.forClass(GaugeValueResponseMessage.class);
        verify(observer2).onNext(responseCaptor2.capture());
        assertThat(responseCaptor2.getValue().getResendInit()).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void collectAggregatesSkipsCheckForDeletedAlerts() {
        StreamObserver<AggregateResponseMessage> observer = mock(StreamObserver.class);
        OldAggregateMessage request = OldAggregateMessage.newBuilder()
                .setAgentId("agent1")
                .setCaptureTime(120_000L)
                .addAllAggregatesByType(Collections.emptyList())
                .build();

        collectorService.collectAggregates(request, observer);

        verify(observer).onNext(any(AggregateResponseMessage.class));
        verify(observer).onCompleted();
        verify(centralAlertingService, never()).checkForDeletedAlerts(anyString(), any());
        verify(centralAlertingService).checkAggregateAlertsAsync(
                eq("agent1"), eq("Agent Display"), eq(120_000L),
                eq(CassandraProfile.collector));
    }
}
