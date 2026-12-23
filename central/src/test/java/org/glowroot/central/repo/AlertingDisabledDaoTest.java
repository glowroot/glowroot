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

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class AlertingDisabledDaoTest {

    private Session session;
    private AtomicLong now;
    private PreparedStatement readPS;
    private AlertingDisabledDao alertingDisabledDao;

    @BeforeEach
    public void setUp() throws Exception {
        session = mock(Session.class);
        now = new AtomicLong(1_000L);
        Clock clock = new Clock() {
            @Override
            public long currentTimeMillis() {
                return now.get();
            }
        };
        Map<PreparedStatement, String> sqlByPS = new HashMap<>();
        when(session.prepare(anyString())).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            PreparedStatement ps = mock(PreparedStatement.class);
            sqlByPS.put(ps, sql);
            if (sql.startsWith("select disabled_until_time")) {
                readPS = ps;
            }
            when(ps.bind()).thenAnswer(bindInvocation -> mock(BoundStatement.class, bsInvocation -> {
                if ("getPreparedStatement".equals(bsInvocation.getMethod().getName())) {
                    return ps;
                }
                if (bsInvocation.getMethod().getReturnType()
                        .isAssignableFrom(BoundStatement.class)) {
                    return bsInvocation.getMock();
                }
                return Mockito.RETURNS_DEFAULTS.answer(bsInvocation);
            }));
            return ps;
        });
        when(session.writeAsync(any(BoundStatement.class), any()))
                .thenReturn(CompletableFuture.completedFuture(null));

        alertingDisabledDao = new AlertingDisabledDao(session, clock);
    }

    @Test
    public void cachesEmptyResultAcrossReads() {
        AsyncResultSet emptyResults = mock(AsyncResultSet.class);
        when(emptyResults.one()).thenReturn(null);
        when(session.readAsync(any(BoundStatement.class), any()))
                .thenReturn(CompletableFuture.completedFuture(emptyResults));

        Long first = alertingDisabledDao.getAlertingDisabledUntilTime(
                "agent1", CassandraProfile.collector).toCompletableFuture().join();
        Long second = alertingDisabledDao.getAlertingDisabledUntilTime(
                "agent1", CassandraProfile.rollup).toCompletableFuture().join();

        assertThat(first).isNull();
        assertThat(second).isNull();
        verify(session, times(1)).readAsync(any(BoundStatement.class), any());
        verify(readPS, times(1)).bind();
    }

    @Test
    public void cachesTimestampAndExpiresBasedOnClockWithoutRequerying() {
        Row row = mock(Row.class);
        when(row.getInstant(0)).thenReturn(Instant.ofEpochMilli(5_000L));
        AsyncResultSet results = mock(AsyncResultSet.class);
        when(results.one()).thenReturn(row);
        when(session.readAsync(any(BoundStatement.class), any()))
                .thenReturn(CompletableFuture.completedFuture(results));

        Long beforeExpiry = alertingDisabledDao.getAlertingDisabledUntilTime(
                "agent1", CassandraProfile.collector).toCompletableFuture().join();
        assertThat(beforeExpiry).isEqualTo(5_000L);

        now.set(5_000L);
        Long atExpiry = alertingDisabledDao.getAlertingDisabledUntilTime(
                "agent1", CassandraProfile.collector).toCompletableFuture().join();
        assertThat(atExpiry).isNull();

        verify(session, times(1)).readAsync(any(BoundStatement.class), any());
    }

    @Test
    public void setAlertingDisabledUntilTimeInvalidatesCache() {
        AsyncResultSet emptyResults = mock(AsyncResultSet.class);
        when(emptyResults.one()).thenReturn(null);

        Row disabledRow = mock(Row.class);
        when(disabledRow.getInstant(0)).thenReturn(Instant.ofEpochMilli(20_000L));
        AsyncResultSet disabledResults = mock(AsyncResultSet.class);
        when(disabledResults.one()).thenReturn(disabledRow);

        when(session.readAsync(any(BoundStatement.class), any()))
                .thenReturn(CompletableFuture.completedFuture(emptyResults))
                .thenReturn(CompletableFuture.completedFuture(disabledResults))
                .thenReturn(CompletableFuture.completedFuture(emptyResults));

        assertThat(alertingDisabledDao.getAlertingDisabledUntilTime(
                "agent1", CassandraProfile.collector).toCompletableFuture().join()).isNull();

        alertingDisabledDao.setAlertingDisabledUntilTime(
                "agent1", 20_000L, CassandraProfile.web).toCompletableFuture().join();
        assertThat(alertingDisabledDao.getAlertingDisabledUntilTime(
                "agent1", CassandraProfile.collector).toCompletableFuture().join())
                .isEqualTo(20_000L);

        alertingDisabledDao.setAlertingDisabledUntilTime(
                "agent1", null, CassandraProfile.web).toCompletableFuture().join();
        assertThat(alertingDisabledDao.getAlertingDisabledUntilTime(
                "agent1", CassandraProfile.collector).toCompletableFuture().join()).isNull();

        verify(session, times(3)).readAsync(any(BoundStatement.class), any());
    }
}
