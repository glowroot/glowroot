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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import com.datastax.oss.driver.api.core.cql.AsyncResultSet;
import com.datastax.oss.driver.api.core.cql.BoundStatement;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.Row;
import com.datastax.oss.driver.api.core.uuid.Uuids;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.MoreExecutors;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import org.glowroot.central.repo.Common.NeedsRollupKey;
import org.glowroot.central.util.ClusterManager;
import org.glowroot.central.util.Session;
import org.glowroot.common.util.Clock;
import org.glowroot.common2.config.ImmutableCentralStorageConfig;
import org.glowroot.common2.repo.CassandraProfile;
import org.glowroot.common2.repo.ConfigRepository.RollupConfig;
import org.glowroot.wire.api.model.CollectorServiceOuterClass.GaugeValueMessage.GaugeValue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class GaugeValueDaoTest {

    @Test
    public void rollupContinuesNewerIntervalsAndPropagatesFailureWhenChildHasParent()
            throws Exception {
        UUID uuid1 = Uuids.timeBased();
        UUID uuid2 = Uuids.timeBased();
        long t1 = 60_000L;
        long t2 = 120_000L;

        TestContext ctx = createContext(
                "gauge_needs_rollup_1",
                List.of(mockNeedsRollupRow(t1, uuid1, Set.of("gauge1")),
                        mockNeedsRollupRow(t2, uuid2, Set.of("gauge1"))));

        AsyncResultSet secondIntervalResults = resultSet(List.of(mockGaugeRow(42.0, 2L)));
        when(ctx.session.readAsyncWarnIfNoRows(any(BoundStatement.class),
                eq(CassandraProfile.rollup), anyString(), eq("parent::child1"), eq("gauge1"),
                anyLong(), anyLong(), eq(1)))
                .thenReturn(CompletableFuture.failedFuture(
                        new RuntimeException("simulated timeout")))
                .thenReturn(CompletableFuture.completedFuture(secondIntervalResults));

        assertThatThrownBy(() -> ctx.dao.rollup("parent::child1").toCompletableFuture()
                .get(2, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(RuntimeException.class)
                .hasRootCauseMessage("simulated timeout");

        verify(ctx.session, times(2)).readAsyncWarnIfNoRows(any(BoundStatement.class),
                eq(CassandraProfile.rollup), anyString(), eq("parent::child1"), eq("gauge1"),
                anyLong(), anyLong(), eq(1));

        List<BoundStatement> readStatements = captureReadStatements(ctx.session);
        assertThat(readStatements).anyMatch(bs ->
                ctx.sql(bs).contains("from gauge_needs_rollup_2 "));

        List<BoundStatement> writes = captureWriteStatements(ctx.session);
        assertThat(writes).anyMatch(bs ->
                ctx.sql(bs).startsWith("insert into gauge_value_rollup_1 "));

        BoundStatement needsChildInsert = findStatement(writes, ctx,
                "insert into gauge_needs_rollup_from_child");
        assertThat(needsChildInsert).isNotNull();
        verify(needsChildInsert).setString(0, "parent::");
        verify(needsChildInsert).setInstant(1, Instant.ofEpochMilli(t2));
        verify(needsChildInsert).setString(3, "parent::child1");
        verify(ctx.session, never()).writeAsync(any(BoundStatement.class),
                eq(CassandraProfile.collector));

        assertThat(writes).anyMatch(bs ->
                ctx.sql(bs).startsWith("insert into gauge_needs_rollup_2 "));

        List<BoundStatement> deletes = findStatements(writes, ctx,
                "delete from gauge_needs_rollup_1 ");
        assertThat(deletes).hasSize(1);
        verify(deletes.get(0)).setInstant(1, Instant.ofEpochMilli(t2));
        verify(deletes.get(0)).setUuid(2, uuid2);
        verify(deletes.get(0), never()).setInstant(1, Instant.ofEpochMilli(t1));
        verify(deletes.get(0), never()).setUuid(2, uuid1);
    }

    @Test
    public void rollupCompletesNormallyWhenTopLevelLeafIntervalFails() throws Exception {
        UUID uuid1 = Uuids.timeBased();
        UUID uuid2 = Uuids.timeBased();
        long t1 = 60_000L;
        long t2 = 120_000L;

        TestContext ctx = createContext(
                "gauge_needs_rollup_1",
                List.of(mockNeedsRollupRow(t1, uuid1, Set.of("gauge1")),
                        mockNeedsRollupRow(t2, uuid2, Set.of("gauge1"))));

        AsyncResultSet secondIntervalResults = resultSet(List.of(mockGaugeRow(42.0, 2L)));
        when(ctx.session.readAsyncWarnIfNoRows(any(BoundStatement.class),
                eq(CassandraProfile.rollup), anyString(), eq("agent1"), eq("gauge1"),
                anyLong(), anyLong(), eq(1)))
                .thenReturn(CompletableFuture.failedFuture(
                        new RuntimeException("simulated timeout")))
                .thenReturn(CompletableFuture.completedFuture(secondIntervalResults));

        ctx.dao.rollup("agent1").toCompletableFuture().get(2, TimeUnit.SECONDS);

        List<BoundStatement> writes = captureWriteStatements(ctx.session);
        assertThat(writes).anyMatch(bs ->
                ctx.sql(bs).startsWith("insert into gauge_value_rollup_1 "));
        assertThat(writes).anyMatch(bs ->
                ctx.sql(bs).startsWith("insert into gauge_needs_rollup_2 "));

        List<BoundStatement> deletes = findStatements(writes, ctx,
                "delete from gauge_needs_rollup_1 ");
        assertThat(deletes).hasSize(1);
        verify(deletes.get(0)).setInstant(1, Instant.ofEpochMilli(t2));
        verify(deletes.get(0)).setUuid(2, uuid2);
        verify(deletes.get(0), never()).setUuid(2, uuid1);
    }

    @Test
    public void rollupFromChildrenContinuesNewerIntervalsAndPropagatesFailureWhenIntermediateRollupHasParent()
            throws Exception {
        UUID uuid1 = Uuids.timeBased();
        UUID uuid2 = Uuids.timeBased();
        long t1 = 60_000L;
        long t2 = 120_000L;

        TestContext ctx = createContext(
                "gauge_needs_rollup_from_child",
                List.of(mockNeedsRollupFromChildRow(t1, uuid1, "gp::parent1::child1",
                                Set.of("gauge1")),
                        mockNeedsRollupFromChildRow(t2, uuid2, "gp::parent1::child1",
                                Set.of("gauge1"))));

        AsyncResultSet secondIntervalResults = resultSet(List.of(mockGaugeRow(42.0, 2L)));
        when(ctx.session.readAsyncWarnIfNoRows(any(BoundStatement.class),
                eq(CassandraProfile.rollup), anyString(), eq("gp::parent1::child1"), eq("gauge1"),
                anyLong(), eq(1)))
                .thenReturn(CompletableFuture.failedFuture(
                        new RuntimeException("simulated timeout")))
                .thenReturn(CompletableFuture.completedFuture(secondIntervalResults));

        assertThatThrownBy(() -> ctx.dao.rollup("gp::parent1::").toCompletableFuture()
                .get(2, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(RuntimeException.class)
                .hasRootCauseMessage("simulated timeout");

        verify(ctx.session, times(2)).readAsyncWarnIfNoRows(any(BoundStatement.class),
                eq(CassandraProfile.rollup), anyString(), eq("gp::parent1::child1"), eq("gauge1"),
                anyLong(), eq(1));

        List<BoundStatement> readStatements = captureReadStatements(ctx.session);
        assertThat(readStatements).anyMatch(bs ->
                ctx.sql(bs).contains("from gauge_needs_rollup_2 "));

        List<BoundStatement> writes = captureWriteStatements(ctx.session);
        assertThat(writes).anyMatch(bs ->
                ctx.sql(bs).startsWith("insert into gauge_value_rollup_1 "));

        BoundStatement needsChildInsert = findStatement(writes, ctx,
                "insert into gauge_needs_rollup_from_child");
        assertThat(needsChildInsert).isNotNull();
        verify(needsChildInsert).setString(0, "gp::");
        verify(needsChildInsert).setInstant(1, Instant.ofEpochMilli(t2));
        verify(needsChildInsert).setString(3, "gp::parent1::");

        assertThat(writes).anyMatch(bs ->
                ctx.sql(bs).startsWith("insert into gauge_needs_rollup_2 "));

        List<BoundStatement> deletes = findStatements(writes, ctx,
                "delete from gauge_needs_rollup_from_child");
        assertThat(deletes).hasSize(1);
        verify(deletes.get(0)).setInstant(1, Instant.ofEpochMilli(t2));
        verify(deletes.get(0)).setUuid(2, uuid2);
        verify(deletes.get(0), never()).setUuid(2, uuid1);
    }

    @Test
    public void rollupFromChildrenCompletesNormallyWhenTopLevelRollupIntervalFails()
            throws Exception {
        UUID uuid1 = Uuids.timeBased();
        UUID uuid2 = Uuids.timeBased();
        long t1 = 60_000L;
        long t2 = 120_000L;

        TestContext ctx = createContext(
                "gauge_needs_rollup_from_child",
                List.of(mockNeedsRollupFromChildRow(t1, uuid1, "parent::child1", Set.of("gauge1")),
                        mockNeedsRollupFromChildRow(t2, uuid2, "parent::child1",
                                Set.of("gauge1"))));

        AsyncResultSet secondIntervalResults = resultSet(List.of(mockGaugeRow(42.0, 2L)));
        when(ctx.session.readAsyncWarnIfNoRows(any(BoundStatement.class),
                eq(CassandraProfile.rollup), anyString(), eq("parent::child1"), eq("gauge1"),
                anyLong(), eq(1)))
                .thenReturn(CompletableFuture.failedFuture(
                        new RuntimeException("simulated timeout")))
                .thenReturn(CompletableFuture.completedFuture(secondIntervalResults));

        ctx.dao.rollup("parent::").toCompletableFuture().get(2, TimeUnit.SECONDS);

        List<BoundStatement> writes = captureWriteStatements(ctx.session);
        assertThat(writes).anyMatch(bs ->
                ctx.sql(bs).startsWith("insert into gauge_value_rollup_1 "));
        assertThat(writes).anyMatch(bs ->
                ctx.sql(bs).startsWith("insert into gauge_needs_rollup_2 "));

        List<BoundStatement> deletes = findStatements(writes, ctx,
                "delete from gauge_needs_rollup_from_child");
        assertThat(deletes).hasSize(1);
        verify(deletes.get(0)).setInstant(1, Instant.ofEpochMilli(t2));
        verify(deletes.get(0)).setUuid(2, uuid2);
        verify(deletes.get(0), never()).setUuid(2, uuid1);
    }

    @Test
    public void rollupPagesPastEmptyFirstPageWithMorePagesAndWritesRollupValue() throws Exception {
        UUID uuid1 = Uuids.timeBased();
        long t1 = 60_000L;

        TestContext ctx = createContext(
                "gauge_needs_rollup_1",
                List.of(mockNeedsRollupRow(t1, uuid1, Set.of("gauge1"))));

        AsyncResultSet secondPage = resultSet(List.of(mockGaugeRow(42.0, 2L)));
        AsyncResultSet firstPage = mock(AsyncResultSet.class);
        when(firstPage.currentPage()).thenReturn(Collections.emptyList());
        when(firstPage.hasMorePages()).thenReturn(true);
        when(firstPage.fetchNextPage())
                .thenReturn(CompletableFuture.completedFuture(secondPage));

        when(ctx.session.readAsyncWarnIfNoRows(any(BoundStatement.class),
                eq(CassandraProfile.rollup), anyString(), eq("agent1"), eq("gauge1"),
                anyLong(), anyLong(), eq(1)))
                .thenReturn(CompletableFuture.completedFuture(firstPage));

        ctx.dao.rollup("agent1").toCompletableFuture().get(2, TimeUnit.SECONDS);

        List<BoundStatement> writes = captureWriteStatements(ctx.session);
        BoundStatement insert = findStatement(writes, ctx, "insert into gauge_value_rollup_1 ");
        assertThat(insert).isNotNull();
        verify(insert).setDouble(3, 42.0);
        verify(insert).setLong(4, 2L);

        List<BoundStatement> deletes = findStatements(writes, ctx,
                "delete from gauge_needs_rollup_1 ");
        assertThat(deletes).hasSize(1);
        verify(deletes.get(0)).setInstant(1, Instant.ofEpochMilli(t1));
        verify(deletes.get(0)).setUuid(2, uuid1);
    }

    @Test
    public void rollupSkipsWriteWithoutIllegalStateExceptionWhenAllPagesAreEmpty()
            throws Exception {
        UUID uuid1 = Uuids.timeBased();
        long t1 = 60_000L;

        TestContext ctx = createContext(
                "gauge_needs_rollup_1",
                List.of(mockNeedsRollupRow(t1, uuid1, Set.of("gauge1"))));

        AsyncResultSet secondPage = resultSet(Collections.emptyList());
        AsyncResultSet firstPage = mock(AsyncResultSet.class);
        when(firstPage.currentPage()).thenReturn(Collections.emptyList());
        when(firstPage.hasMorePages()).thenReturn(true);
        when(firstPage.fetchNextPage())
                .thenReturn(CompletableFuture.completedFuture(secondPage));

        when(ctx.session.readAsyncWarnIfNoRows(any(BoundStatement.class),
                eq(CassandraProfile.rollup), anyString(), eq("agent1"), eq("gauge1"),
                anyLong(), anyLong(), eq(1)))
                .thenReturn(CompletableFuture.completedFuture(firstPage));

        ctx.dao.rollup("agent1").toCompletableFuture().get(2, TimeUnit.SECONDS);

        List<BoundStatement> writes = captureWriteStatements(ctx.session);
        assertThat(writes).noneMatch(bs ->
                ctx.sql(bs).startsWith("insert into gauge_value_rollup_1 "));

        List<BoundStatement> deletes = findStatements(writes, ctx,
                "delete from gauge_needs_rollup_1 ");
        assertThat(deletes).hasSize(1);
        verify(deletes.get(0)).setInstant(1, Instant.ofEpochMilli(t1));
        verify(deletes.get(0)).setUuid(2, uuid1);
    }

    @Test
    public void rollupContinuesHigherLevelsAndPropagatesFailureWhenNeedsRollup1ReadFailsForChild()
            throws Exception {
        TestContext ctx = createContext("gauge_needs_rollup_1", Collections.emptyList());
        AsyncResultSet emptyResults = resultSet(Collections.emptyList());

        when(ctx.session.readAsync(any(BoundStatement.class), eq(CassandraProfile.rollup)))
                .thenAnswer(invocation -> {
                    BoundStatement bs = invocation.getArgument(0);
                    if (ctx.sql(bs).contains("from gauge_needs_rollup_1 ")) {
                        return CompletableFuture.failedFuture(
                                new RuntimeException("needs_rollup_1 read timeout"));
                    }
                    return CompletableFuture.completedFuture(emptyResults);
                });

        assertThatThrownBy(() -> ctx.dao.rollup("parent::child1").toCompletableFuture()
                .get(2, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(RuntimeException.class)
                .hasRootCauseMessage("needs_rollup_1 read timeout");

        List<BoundStatement> readStatements = captureReadStatements(ctx.session);
        assertThat(readStatements).anyMatch(bs ->
                ctx.sql(bs).contains("from gauge_needs_rollup_2 "));
        assertThat(readStatements).anyMatch(bs ->
                ctx.sql(bs).contains("from gauge_needs_rollup_3 "));
    }

    @Test
    public void storeRateLimitsGaugeNameInsertsPerDayReleasesOnFailureAndResetsOnTruncate()
            throws Exception {
        TestContext ctx = createContext("gauge_needs_rollup_1", Collections.emptyList());
        AsyncResultSet emptyResults = resultSet(Collections.emptyList());
        java.util.concurrent.atomic.AtomicBoolean failNextGaugeNameWrite =
                new java.util.concurrent.atomic.AtomicBoolean();

        when(ctx.session.writeAsync(any(BoundStatement.class), eq(CassandraProfile.collector)))
                .thenAnswer(invocation -> {
                    BoundStatement bs = invocation.getArgument(0);
                    if (ctx.sql(bs).startsWith("insert into gauge_name ")
                            && failNextGaugeNameWrite.compareAndSet(true, false)) {
                        return CompletableFuture.failedFuture(
                                new RuntimeException("simulated gauge_name write failure"));
                    }
                    return CompletableFuture.completedFuture(emptyResults);
                });

        GaugeValue g1Sample1 = GaugeValue.newBuilder()
                .setGaugeName("g1")
                .setCaptureTime(10_000L)
                .setValue(1.0)
                .setWeight(1)
                .build();
        GaugeValue g1Sample2 = GaugeValue.newBuilder()
                .setGaugeName("g1")
                .setCaptureTime(20_000L)
                .setValue(2.0)
                .setWeight(1)
                .build();

        // First store writes gauge_name for both leaf and parent rollup IDs (2 inserts)
        ctx.dao.store("parent::child1", List.of(g1Sample1)).toCompletableFuture()
                .get(2, TimeUnit.SECONDS);
        assertThat(findStatements(captureCollectorWriteStatements(ctx.session), ctx,
                "insert into gauge_name ")).hasSize(2);

        // Second store on the same UTC day is suppressed by RateLimiter (still 2 inserts total)
        ctx.dao.store("parent::child1", List.of(g1Sample2)).toCompletableFuture()
                .get(2, TimeUnit.SECONDS);
        assertThat(findStatements(captureCollectorWriteStatements(ctx.session), ctx,
                "insert into gauge_name ")).hasSize(2);

        // Next UTC day produces a new rollupCaptureTime key and inserts again (+2 = 4 inserts)
        GaugeValue g1NextDay = GaugeValue.newBuilder()
                .setGaugeName("g1")
                .setCaptureTime(TimeUnit.DAYS.toMillis(1) + 10_000L)
                .setValue(3.0)
                .setWeight(1)
                .build();
        ctx.dao.store("parent::child1", List.of(g1NextDay)).toCompletableFuture()
                .get(2, TimeUnit.SECONDS);
        assertThat(findStatements(captureCollectorWriteStatements(ctx.session), ctx,
                "insert into gauge_name ")).hasSize(4);

        // Failed gauge_name write releases rateLimiter key so subsequent retry succeeds
        GaugeValue g2Sample = GaugeValue.newBuilder()
                .setGaugeName("g2")
                .setCaptureTime(30_000L)
                .setValue(1.0)
                .setWeight(1)
                .build();
        failNextGaugeNameWrite.set(true);
        assertThatThrownBy(() -> ctx.dao.store("agentOnly", List.of(g2Sample))
                .toCompletableFuture().get(2, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasRootCauseMessage("simulated gauge_name write failure");
        assertThat(findStatements(captureCollectorWriteStatements(ctx.session), ctx,
                "insert into gauge_name ")).hasSize(5);

        ctx.dao.store("agentOnly", List.of(g2Sample)).toCompletableFuture()
                .get(2, TimeUnit.SECONDS);
        assertThat(findStatements(captureCollectorWriteStatements(ctx.session), ctx,
                "insert into gauge_name ")).hasSize(6);

        // truncateAll clears GaugeNameDao RateLimiter
        ctx.dao.truncateAll();
        ctx.dao.store("parent::child1", List.of(g1Sample1)).toCompletableFuture()
                .get(2, TimeUnit.SECONDS);
        assertThat(findStatements(captureCollectorWriteStatements(ctx.session), ctx,
                "insert into gauge_name ")).hasSize(8);
    }

    @Test
    public void rollupBoundsPerGaugeConcurrencyToFour() throws Exception {
        assertThat(GaugeValueDaoImpl.MAX_CONCURRENT_GAUGE_ROLLUPS).isEqualTo(4);

        UUID uuid1 = Uuids.timeBased();
        long t1 = 60_000L;
        Set<String> gaugeNames = new LinkedHashSet<>();
        for (int i = 0; i < 10; i++) {
            gaugeNames.add("gauge" + i);
        }

        TestContext ctx = createContext(
                "gauge_needs_rollup_1",
                List.of(mockNeedsRollupRow(t1, uuid1, gaugeNames)));

        AtomicInteger inFlightGauges = new AtomicInteger();
        AtomicInteger maxInFlightGauges = new AtomicInteger();
        AtomicInteger totalGaugeReads = new AtomicInteger();
        Queue<CompletableFuture<AsyncResultSet>> pendingReads = new ArrayDeque<>();

        when(ctx.session.readAsyncWarnIfNoRows(any(BoundStatement.class),
                eq(CassandraProfile.rollup), anyString(), eq("agent1"), anyString(),
                anyLong(), anyLong(), eq(1)))
                .thenAnswer(invocation -> {
                    int active = inFlightGauges.incrementAndGet();
                    maxInFlightGauges.accumulateAndGet(active, Math::max);
                    totalGaugeReads.incrementAndGet();
                    CompletableFuture<AsyncResultSet> pending = new CompletableFuture<>();
                    pendingReads.add(pending);
                    return pending;
                });

        CompletableFuture<?> rollupFuture = ctx.dao.rollup("agent1").toCompletableFuture();
        assertThat(pendingReads).hasSize(4);
        assertThat(inFlightGauges.get()).isEqualTo(4);

        while (!pendingReads.isEmpty()) {
            CompletableFuture<AsyncResultSet> next = pendingReads.poll();
            inFlightGauges.decrementAndGet();
            next.complete(resultSet(List.of(mockGaugeRow(10.0, 1L))));
        }

        rollupFuture.get(2, TimeUnit.SECONDS);
        assertThat(totalGaugeReads.get()).isEqualTo(10);
        assertThat(maxInFlightGauges.get()).isEqualTo(4);
        assertThat(findStatements(captureWriteStatements(ctx.session), ctx,
                "insert into gauge_value_rollup_1 ")).hasSize(10);
    }

    @Test
    public void rollupFromChildrenBoundsPerGaugeConcurrencyToFour() throws Exception {
        UUID uuid1 = Uuids.timeBased();
        long t1 = 60_000L;
        Set<String> gaugeNames = new LinkedHashSet<>();
        for (int i = 0; i < 10; i++) {
            gaugeNames.add("gauge" + i);
        }

        TestContext ctx = createContext(
                "gauge_needs_rollup_from_child",
                List.of(mockNeedsRollupFromChildRow(t1, uuid1, "parent::child1", gaugeNames)));

        AtomicInteger inFlightGauges = new AtomicInteger();
        AtomicInteger maxInFlightGauges = new AtomicInteger();
        AtomicInteger totalGaugeReads = new AtomicInteger();
        Queue<CompletableFuture<AsyncResultSet>> pendingReads = new ArrayDeque<>();

        when(ctx.session.readAsyncWarnIfNoRows(any(BoundStatement.class),
                eq(CassandraProfile.rollup), anyString(), eq("parent::child1"), anyString(),
                anyLong(), eq(1)))
                .thenAnswer(invocation -> {
                    int active = inFlightGauges.incrementAndGet();
                    maxInFlightGauges.accumulateAndGet(active, Math::max);
                    totalGaugeReads.incrementAndGet();
                    CompletableFuture<AsyncResultSet> pending = new CompletableFuture<>();
                    pendingReads.add(pending);
                    return pending;
                });

        CompletableFuture<?> rollupFuture = ctx.dao.rollup("parent::").toCompletableFuture();
        assertThat(pendingReads).hasSize(4);
        assertThat(inFlightGauges.get()).isEqualTo(4);

        while (!pendingReads.isEmpty()) {
            CompletableFuture<AsyncResultSet> next = pendingReads.poll();
            inFlightGauges.decrementAndGet();
            next.complete(resultSet(List.of(mockGaugeRow(10.0, 1L))));
        }

        rollupFuture.get(2, TimeUnit.SECONDS);
        assertThat(totalGaugeReads.get()).isEqualTo(10);
        assertThat(maxInFlightGauges.get()).isEqualTo(4);
        assertThat(findStatements(captureWriteStatements(ctx.session), ctx,
                "insert into gauge_value_rollup_1 ")).hasSize(10);
    }

    @Test
    public void rollupFromChildrenUsesRecentWindowBetweenPeriodicFullSweepsAndResetsOnFailure()
            throws Exception {
        long t0 = TimeUnit.DAYS.toMillis(200);
        AtomicLong now = new AtomicLong(t0);
        Clock clock = new Clock() {
            @Override
            public long currentTimeMillis() {
                return now.get();
            }
        };
        TestContext ctx = createContext(
                "gauge_needs_rollup_from_child",
                Collections.emptyList(),
                clock);

        AsyncResultSet emptyResults = resultSet(Collections.emptyList());
        AtomicReference<List<Row>> fromChildRows = new AtomicReference<>(Collections.emptyList());
        when(ctx.session.readAsync(any(BoundStatement.class), eq(CassandraProfile.rollup)))
                .thenAnswer(invocation -> {
                    String sql = ctx.sql(invocation.getArgument(0));
                    if (sql.contains("from gauge_needs_rollup_from_child ")) {
                        return CompletableFuture.completedFuture(resultSet(fromChildRows.get()));
                    }
                    return CompletableFuture.completedFuture(emptyResults);
                });
        when(ctx.session.readAsyncWarnIfNoRows(any(BoundStatement.class),
                eq(CassandraProfile.rollup), anyString(), any(), any(), anyLong(), eq(1)))
                .thenReturn(CompletableFuture.failedFuture(
                        new RuntimeException("simulated gauge read failure")));

        String fromChildPrefix =
                "select capture_time, uniqueness, child_agent_rollup, gauge_names from "
                        + "gauge_needs_rollup_from_child where agent_rollup = ? and "
                        + "capture_time > ?";

        // Call 1 (t0): initial full sweep scans 2 days
        ctx.dao.rollup("parent::").toCompletableFuture().get(2, TimeUnit.SECONDS);
        verify(latestStatement(captureReadStatements(ctx.session), ctx, fromChildPrefix))
                .setInstant(1, Instant.ofEpochMilli(t0 - TimeUnit.DAYS.toMillis(2)));

        // Call 2 (t0 + 1m): recent window scans 10 minutes
        long t1 = t0 + TimeUnit.MINUTES.toMillis(1);
        now.set(t1);
        ctx.dao.rollup("parent::").toCompletableFuture().get(2, TimeUnit.SECONDS);
        verify(latestStatement(captureReadStatements(ctx.session), ctx, fromChildPrefix))
                .setInstant(1, Instant.ofEpochMilli(t1 - TimeUnit.MINUTES.toMillis(10)));

        // Call 3 (t0 + 2m): recent window encounters a failure -> resets window
        long t2 = t0 + TimeUnit.MINUTES.toMillis(2);
        now.set(t2);
        fromChildRows.set(List.of(mockNeedsRollupFromChildRow(t2 - TimeUnit.MINUTES.toMillis(1),
                Uuids.timeBased(), "parent::child1", Set.of("gauge1"))));
        ctx.dao.rollup("parent::").toCompletableFuture().get(2, TimeUnit.SECONDS);
        verify(latestStatement(captureReadStatements(ctx.session), ctx, fromChildPrefix))
                .setInstant(1, Instant.ofEpochMilli(t2 - TimeUnit.MINUTES.toMillis(10)));

        // Call 4 (t0 + 3m): immediately runs a full sweep after failure
        long t3 = t0 + TimeUnit.MINUTES.toMillis(3);
        now.set(t3);
        fromChildRows.set(Collections.emptyList());
        ctx.dao.rollup("parent::").toCompletableFuture().get(2, TimeUnit.SECONDS);
        verify(latestStatement(captureReadStatements(ctx.session), ctx, fromChildPrefix))
                .setInstant(1, Instant.ofEpochMilli(t3 - TimeUnit.DAYS.toMillis(2)));

        // Call 5 (t0 + 4m): back to recent window
        long t4 = t0 + TimeUnit.MINUTES.toMillis(4);
        now.set(t4);
        ctx.dao.rollup("parent::").toCompletableFuture().get(2, TimeUnit.SECONDS);
        verify(latestStatement(captureReadStatements(ctx.session), ctx, fromChildPrefix))
                .setInstant(1, Instant.ofEpochMilli(t4 - TimeUnit.MINUTES.toMillis(10)));

        // Call 6 (t0 + 18m): 15 minutes after Call 4 -> periodic full sweep
        long t18 = t0 + TimeUnit.MINUTES.toMillis(18);
        now.set(t18);
        ctx.dao.rollup("parent::").toCompletableFuture().get(2, TimeUnit.SECONDS);
        verify(latestStatement(captureReadStatements(ctx.session), ctx, fromChildPrefix))
                .setInstant(1, Instant.ofEpochMilli(t18 - TimeUnit.DAYS.toMillis(2)));

        // Call 7 (t0 + 19m): truncateAll resets window -> immediate full sweep
        ctx.dao.truncateAll();
        long t19 = t0 + TimeUnit.MINUTES.toMillis(19);
        now.set(t19);
        ctx.dao.rollup("parent::").toCompletableFuture().get(2, TimeUnit.SECONDS);
        verify(latestStatement(captureReadStatements(ctx.session), ctx, fromChildPrefix))
                .setInstant(1, Instant.ofEpochMilli(t19 - TimeUnit.DAYS.toMillis(2)));
    }

    private static BoundStatement latestStatement(List<BoundStatement> statements, TestContext ctx,
            String sqlPrefix) {
        List<BoundStatement> matching = findStatements(statements, ctx, sqlPrefix);
        assertThat(matching).isNotEmpty();
        return matching.get(matching.size() - 1);
    }

    private static TestContext createContext(String needsRollupTableFragment,
            List<Row> needsRollupRows) throws Exception {
        return createContext(needsRollupTableFragment, needsRollupRows, new Clock() {
            @Override
            public long currentTimeMillis() {
                return 1_000_000L;
            }
        });
    }

    private static TestContext createContext(String needsRollupTableFragment,
            List<Row> needsRollupRows, Clock clock) throws Exception {
        Session session = mock(Session.class);
        ConfigRepositoryImpl configRepository = mock(ConfigRepositoryImpl.class);
        when(configRepository.getRollupConfigs())
                .thenReturn(ImmutableList.copyOf(RollupConfig.buildRollupConfigs()));
        when(configRepository.getCentralStorageConfig()).thenAnswer(ignored ->
                CompletableFuture.completedFuture(ImmutableCentralStorageConfig.builder().build()));

        ClusterManager clusterManager = mock(ClusterManager.class);
        when(clusterManager.<NeedsRollupKey, ImmutableSet<String>>createReplicatedMap(
                anyString(), anyLong(), any()))
                .thenAnswer(ignored -> new ConcurrentHashMap<NeedsRollupKey, ImmutableSet<String>>());

        Map<PreparedStatement, String> sqlByPS = new HashMap<>();
        when(session.prepare(anyString())).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            PreparedStatement ps = mock(PreparedStatement.class);
            sqlByPS.put(ps, sql);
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

        AsyncResultSet needsRollupResults = resultSet(needsRollupRows);
        AsyncResultSet emptyResults = resultSet(Collections.emptyList());

        when(session.readAsync(any(BoundStatement.class), eq(CassandraProfile.rollup)))
                .thenAnswer(invocation -> {
                    BoundStatement bs = invocation.getArgument(0);
                    String sql = sqlByPS.get(bs.getPreparedStatement());
                    if (sql != null && sql.contains(needsRollupTableFragment)) {
                        return CompletableFuture.completedFuture(needsRollupResults);
                    }
                    return CompletableFuture.completedFuture(emptyResults);
                });

        when(session.writeAsync(any(BoundStatement.class), eq(CassandraProfile.rollup)))
                .thenAnswer(ignored -> CompletableFuture.completedFuture(emptyResults));

        GaugeValueDaoImpl dao = new GaugeValueDaoImpl(session, configRepository, clusterManager,
                MoreExecutors.newDirectExecutorService(), 0, clock);
        return new TestContext(dao, session, sqlByPS);
    }

    private static List<BoundStatement> captureReadStatements(Session session) {
        ArgumentCaptor<BoundStatement> captor = ArgumentCaptor.forClass(BoundStatement.class);
        verify(session, Mockito.atLeastOnce()).readAsync(captor.capture(),
                eq(CassandraProfile.rollup));
        return captor.getAllValues();
    }

    private static List<BoundStatement> captureWriteStatements(Session session) {
        ArgumentCaptor<BoundStatement> captor = ArgumentCaptor.forClass(BoundStatement.class);
        verify(session, Mockito.atLeastOnce()).writeAsync(captor.capture(),
                eq(CassandraProfile.rollup));
        return captor.getAllValues();
    }

    private static List<BoundStatement> captureCollectorWriteStatements(Session session) {
        ArgumentCaptor<BoundStatement> captor = ArgumentCaptor.forClass(BoundStatement.class);
        verify(session, Mockito.atLeastOnce()).writeAsync(captor.capture(),
                eq(CassandraProfile.collector));
        return captor.getAllValues();
    }

    private static BoundStatement findStatement(List<BoundStatement> statements, TestContext ctx,
            String sqlPrefix) {
        for (BoundStatement statement : statements) {
            if (ctx.sql(statement).startsWith(sqlPrefix)) {
                return statement;
            }
        }
        return null;
    }

    private static List<BoundStatement> findStatements(List<BoundStatement> statements,
            TestContext ctx, String sqlPrefix) {
        List<BoundStatement> matching = new ArrayList<>();
        for (BoundStatement statement : statements) {
            if (ctx.sql(statement).startsWith(sqlPrefix)) {
                matching.add(statement);
            }
        }
        return matching;
    }

    private static Row mockNeedsRollupRow(long captureTime, UUID uniqueness, Set<String> keys) {
        Row row = mock(Row.class);
        when(row.getInstant(0)).thenReturn(Instant.ofEpochMilli(captureTime));
        when(row.getUuid(1)).thenReturn(uniqueness);
        when(row.getSet(2, String.class)).thenReturn(keys);
        return row;
    }

    private static Row mockNeedsRollupFromChildRow(long captureTime, UUID uniqueness,
            String childAgentRollupId, Set<String> keys) {
        Row row = mock(Row.class);
        when(row.getInstant(0)).thenReturn(Instant.ofEpochMilli(captureTime));
        when(row.getUuid(1)).thenReturn(uniqueness);
        when(row.getString(2)).thenReturn(childAgentRollupId);
        when(row.getSet(3, String.class)).thenReturn(keys);
        return row;
    }

    private static Row mockGaugeRow(double value, long weight) {
        Row row = mock(Row.class);
        when(row.getDouble(0)).thenReturn(value);
        when(row.getLong(1)).thenReturn(weight);
        return row;
    }

    private static AsyncResultSet resultSet(List<Row> rows) {
        AsyncResultSet resultSet = mock(AsyncResultSet.class);
        when(resultSet.currentPage()).thenReturn(rows);
        when(resultSet.hasMorePages()).thenReturn(false);
        return resultSet;
    }

    private static final class TestContext {
        private final GaugeValueDaoImpl dao;
        private final Session session;
        private final Map<PreparedStatement, String> sqlByPS;

        private TestContext(GaugeValueDaoImpl dao, Session session,
                Map<PreparedStatement, String> sqlByPS) {
            this.dao = dao;
            this.session = session;
            this.sqlByPS = sqlByPS;
        }

        private String sql(BoundStatement bs) {
            String sql = sqlByPS.get(bs.getPreparedStatement());
            return sql == null ? "" : sql;
        }
    }
}
