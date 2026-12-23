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
package org.glowroot.central.repo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

import com.datastax.oss.driver.api.core.cql.AsyncResultSet;
import com.datastax.oss.driver.api.core.cql.BoundStatement;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.Row;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import org.glowroot.central.util.Session;
import org.glowroot.common.util.Clock;
import org.glowroot.common2.repo.CassandraProfile;
import org.glowroot.wire.api.model.AgentConfigOuterClass.AgentConfig;
import org.glowroot.wire.api.model.AgentConfigOuterClass.AgentConfig.AlertConfig;
import org.glowroot.wire.api.model.AgentConfigOuterClass.AgentConfig.AlertConfig.AlertCondition;
import org.glowroot.wire.api.model.AgentConfigOuterClass.AgentConfig.AlertConfig.AlertCondition.HeartbeatCondition;
import org.glowroot.wire.api.model.AgentConfigOuterClass.AgentConfig.AlertConfig.AlertCondition.MetricCondition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class HeartbeatDaoTest {

    private Session session;
    private AgentConfigDao agentConfigDao;
    private AtomicLong now;
    private HeartbeatDao heartbeatDao;
    private List<String> writtenAgentIds;

    @BeforeEach
    public void setUp() throws Exception {
        session = mock(Session.class);
        agentConfigDao = mock(AgentConfigDao.class);
        now = new AtomicLong(10_000L);
        writtenAgentIds = Collections.synchronizedList(new ArrayList<>());
        Clock clock = new Clock() {
            @Override
            public long currentTimeMillis() {
                return now.get();
            }
        };

        when(session.prepare(anyString())).thenAnswer(invocation -> {
            PreparedStatement ps = mock(PreparedStatement.class);
            when(ps.bind()).thenAnswer(bindInvocation -> {
                List<String> boundStrings = new ArrayList<>();
                return mock(BoundStatement.class, bsInvocation -> {
                    String methodName = bsInvocation.getMethod().getName();
                    if ("getPreparedStatement".equals(methodName)) {
                        return ps;
                    }
                    if ("setString".equals(methodName) && bsInvocation.getArguments().length == 2
                            && Integer.valueOf(0).equals(bsInvocation.getArgument(0))) {
                        boundStrings.add(bsInvocation.getArgument(1));
                    }
                    if ("getString".equals(methodName) && bsInvocation.getArguments().length == 1
                            && Integer.valueOf(0).equals(bsInvocation.getArgument(0))) {
                        return boundStrings.isEmpty() ? null : boundStrings.get(0);
                    }
                    if (bsInvocation.getMethod().getReturnType()
                            .isAssignableFrom(BoundStatement.class)) {
                        return bsInvocation.getMock();
                    }
                    return Mockito.RETURNS_DEFAULTS.answer(bsInvocation);
                });
            });
            return ps;
        });

        when(session.writeAsync(any(BoundStatement.class), any())).thenAnswer(invocation -> {
            BoundStatement bs = invocation.getArgument(0);
            writtenAgentIds.add(bs.getString(0));
            return CompletableFuture.completedFuture(null);
        });

        heartbeatDao = new HeartbeatDao(session, agentConfigDao, clock);
    }

    @Test
    public void skipsWritesWhenNoHeartbeatAlertConfiguredAcrossHierarchy() {
        AgentConfig metricOnlyConfig = AgentConfig.newBuilder()
                .addAlertConfig(AlertConfig.newBuilder()
                        .setCondition(AlertCondition.newBuilder()
                                .setMetricCondition(MetricCondition.newBuilder()
                                        .setMetric("transaction:x-percentile")
                                        .setThreshold(1000)
                                        .setTimePeriodSeconds(60))))
                .build();
        when(agentConfigDao.readAsync("gp::parent::child"))
                .thenReturn(CompletableFuture.completedFuture(metricOnlyConfig));
        when(agentConfigDao.readAsync("gp::parent::"))
                .thenReturn(CompletableFuture.completedFuture(AgentConfig.getDefaultInstance()));
        when(agentConfigDao.readAsync("gp::"))
                .thenReturn(CompletableFuture.completedFuture(null));

        heartbeatDao.store("gp::parent::child").toCompletableFuture().join();

        verify(session, never()).writeAsync(any(BoundStatement.class), any());
        assertThat(writtenAgentIds).isEmpty();
    }

    @Test
    public void writesOnlyRollupLevelsWithHeartbeatAlertConfigured() {
        AgentConfig heartbeatConfig = AgentConfig.newBuilder()
                .addAlertConfig(AlertConfig.newBuilder()
                        .setCondition(AlertCondition.newBuilder()
                                .setHeartbeatCondition(HeartbeatCondition.newBuilder()
                                        .setTimePeriodSeconds(60))))
                .build();
        when(agentConfigDao.readAsync("gp::parent::child"))
                .thenReturn(CompletableFuture.completedFuture(AgentConfig.getDefaultInstance()));
        when(agentConfigDao.readAsync("gp::parent::"))
                .thenReturn(CompletableFuture.completedFuture(heartbeatConfig));
        when(agentConfigDao.readAsync("gp::"))
                .thenReturn(CompletableFuture.completedFuture(AgentConfig.getDefaultInstance()));

        heartbeatDao.store("gp::parent::child").toCompletableFuture().join();

        verify(session, times(1)).writeAsync(any(BoundStatement.class), any());
        assertThat(writtenAgentIds).containsExactly("gp::parent::");
    }

    @Test
    public void throttlesRepeatedWritesWithinMinIntervalAndResumesAfterInterval() {
        AgentConfig heartbeatConfig = AgentConfig.newBuilder()
                .addAlertConfig(AlertConfig.newBuilder()
                        .setCondition(AlertCondition.newBuilder()
                                .setHeartbeatCondition(HeartbeatCondition.newBuilder()
                                        .setTimePeriodSeconds(60))))
                .build();
        when(agentConfigDao.readAsync("gp::parent::child1"))
                .thenReturn(CompletableFuture.completedFuture(AgentConfig.getDefaultInstance()));
        when(agentConfigDao.readAsync("gp::parent::child2"))
                .thenReturn(CompletableFuture.completedFuture(AgentConfig.getDefaultInstance()));
        when(agentConfigDao.readAsync("gp::parent::"))
                .thenReturn(CompletableFuture.completedFuture(heartbeatConfig));
        when(agentConfigDao.readAsync("gp::"))
                .thenReturn(CompletableFuture.completedFuture(AgentConfig.getDefaultInstance()));

        heartbeatDao.store("gp::parent::child1").toCompletableFuture().join();
        now.set(10_000L + HeartbeatDao.MIN_WRITE_INTERVAL_MILLIS - 1);
        heartbeatDao.store("gp::parent::child2").toCompletableFuture().join();

        assertThat(writtenAgentIds).containsExactly("gp::parent::");

        now.set(10_000L + HeartbeatDao.MIN_WRITE_INTERVAL_MILLIS);
        heartbeatDao.store("gp::parent::child2").toCompletableFuture().join();

        assertThat(writtenAgentIds).containsExactly("gp::parent::", "gp::parent::");
    }

    @Test
    public void clearsThrottleTimestampWhenWriteFailsSoNextStoreRetries() {
        AgentConfig heartbeatConfig = AgentConfig.newBuilder()
                .addAlertConfig(AlertConfig.newBuilder()
                        .setCondition(AlertCondition.newBuilder()
                                .setHeartbeatCondition(HeartbeatCondition.newBuilder()
                                        .setTimePeriodSeconds(60))))
                .build();
        when(agentConfigDao.readAsync("agent1"))
                .thenReturn(CompletableFuture.completedFuture(heartbeatConfig));
        when(session.writeAsync(any(BoundStatement.class), any()))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("cassandra write failed")))
                .thenReturn(CompletableFuture.completedFuture(null));

        assertThatThrownBy(() -> heartbeatDao.store("agent1").toCompletableFuture().join())
                .hasCauseInstanceOf(RuntimeException.class);

        heartbeatDao.store("agent1").toCompletableFuture().join();
        verify(session, times(2)).writeAsync(any(BoundStatement.class), any());
    }

    @Test
    public void existsUsesInMemoryHeartbeatCacheForRecentWindowAndFallsBackToCassandra() {
        when(agentConfigDao.readAsync(anyString()))
                .thenReturn(CompletableFuture.completedFuture(AgentConfig.getDefaultInstance()));

        Row row = mock(Row.class);
        AsyncResultSet cassandraHit = mock(AsyncResultSet.class);
        when(cassandraHit.one()).thenReturn(row);
        when(session.readAsync(any(BoundStatement.class), any()))
                .thenReturn(CompletableFuture.completedFuture(cassandraHit));

        now.set(10_000L);
        heartbeatDao.store("gp::parent::child").toCompletableFuture().join();

        boolean inMemoryHit = heartbeatDao.exists(
                "gp::parent::", 5_000L, 15_000L, CassandraProfile.collector)
                .toCompletableFuture().join();
        assertThat(inMemoryHit).isTrue();
        verify(session, never()).readAsync(any(BoundStatement.class), any());

        boolean outOfWindowHit = heartbeatDao.exists(
                "gp::parent::", 1_000L, 9_000L, CassandraProfile.collector)
                .toCompletableFuture().join();
        assertThat(outOfWindowHit).isTrue();
        verify(session, times(1)).readAsync(any(BoundStatement.class), any());
    }

    @Test
    public void doesNotBypassThrottleOnSlightlyOutOfOrderTimestampButResetsOnClockJumpBack() {
        AgentConfig heartbeatConfig = AgentConfig.newBuilder()
                .addAlertConfig(AlertConfig.newBuilder()
                        .setCondition(AlertCondition.newBuilder()
                                .setHeartbeatCondition(HeartbeatCondition.newBuilder()
                                        .setTimePeriodSeconds(60))))
                .build();
        when(agentConfigDao.readAsync("gp::parent::child1"))
                .thenReturn(CompletableFuture.completedFuture(AgentConfig.getDefaultInstance()));
        when(agentConfigDao.readAsync("gp::parent::child2"))
                .thenReturn(CompletableFuture.completedFuture(AgentConfig.getDefaultInstance()));
        when(agentConfigDao.readAsync("gp::parent::"))
                .thenReturn(CompletableFuture.completedFuture(heartbeatConfig));
        when(agentConfigDao.readAsync("gp::"))
                .thenReturn(CompletableFuture.completedFuture(AgentConfig.getDefaultInstance()));

        now.set(10_000L);
        heartbeatDao.store("gp::parent::child1").toCompletableFuture().join();
        assertThat(writtenAgentIds).containsExactly("gp::parent::");

        now.set(9_999L);
        heartbeatDao.store("gp::parent::child2").toCompletableFuture().join();
        assertThat(writtenAgentIds).containsExactly("gp::parent::");

        now.set(10_000L - HeartbeatDao.MIN_WRITE_INTERVAL_MILLIS);
        heartbeatDao.store("gp::parent::child2").toCompletableFuture().join();
        assertThat(writtenAgentIds).containsExactly("gp::parent::", "gp::parent::");
    }
}
