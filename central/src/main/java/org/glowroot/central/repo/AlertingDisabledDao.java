/*
 * Copyright 2019-2023 the original author or authors.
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
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

import com.datastax.oss.driver.api.core.cql.BoundStatement;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.Row;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.primitives.Ints;
import com.google.common.util.concurrent.MoreExecutors;
import org.checkerframework.checker.nullness.qual.Nullable;

import org.glowroot.central.util.AsyncCache;
import org.glowroot.central.util.ClusterManager;
import org.glowroot.central.util.Session;
import org.glowroot.common.util.Clock;
import org.glowroot.common2.repo.AlertingDisabledRepository;
import org.glowroot.common2.repo.CassandraProfile;

import static java.util.concurrent.TimeUnit.MILLISECONDS;

public class AlertingDisabledDao implements AlertingDisabledRepository {

    private final Session session;
    private final Clock clock;
    private final Executor asyncExecutor;

    private final PreparedStatement insertPS;
    private final PreparedStatement deletePS;
    private final PreparedStatement readPS;

    private final AsyncCache<String, Optional<Long>> alertingDisabledCache;

    @VisibleForTesting
    AlertingDisabledDao(Session session, Clock clock) throws Exception {
        this(session, ClusterManager.create(), MoreExecutors.directExecutor(), 1000, clock);
    }

    AlertingDisabledDao(Session session, ClusterManager clusterManager, Executor asyncExecutor,
            int targetMaxActiveAgentsInPast7Days, Clock clock) throws Exception {
        this.session = session;
        this.clock = clock;
        this.asyncExecutor = asyncExecutor;

        session.createTableWithLCS("create table if not exists alerting_disabled (agent_rollup_id"
                + " varchar, disabled_until_time timestamp, primary key (agent_rollup_id))");

        insertPS = session.prepare("insert into alerting_disabled (agent_rollup_id,"
                + " disabled_until_time) values (?, ?) using ttl ?");
        deletePS = session.prepare("delete from alerting_disabled where agent_rollup_id = ?");
        readPS = session.prepare(
                "select disabled_until_time from alerting_disabled where agent_rollup_id = ?");

        alertingDisabledCache = clusterManager.createPerAgentAsyncCache("alertingDisabledCache",
                targetMaxActiveAgentsInPast7Days, new AlertingDisabledCacheLoader());
    }

    @Override
    public CompletionStage<Long> getAlertingDisabledUntilTime(String agentRollupId, CassandraProfile profile) {
        return alertingDisabledCache.get(agentRollupId).thenApply(optional -> {
            Long disabledUntilTime = optional.orElse(null);
            if (disabledUntilTime != null && disabledUntilTime <= clock.currentTimeMillis()) {
                return null;
            }
            return disabledUntilTime;
        });
    }

    @Override
    public CompletionStage<?> setAlertingDisabledUntilTime(String agentRollupId, @Nullable Long disabledUntilTime, CassandraProfile profile) {
        if (disabledUntilTime == null) {
            BoundStatement boundStatement = deletePS.bind()
                .setString(0, agentRollupId);
            return session.writeAsync(boundStatement, profile)
                    .thenRun(() -> alertingDisabledCache.invalidate(agentRollupId));
        } else {
            int i = 0;
            BoundStatement boundStatement = insertPS.bind()
                .setString(i++, agentRollupId)
                .setInstant(i++, Instant.ofEpochMilli(disabledUntilTime))
                .setInt(i++, Ints.saturatedCast(
                    MILLISECONDS.toSeconds(disabledUntilTime - clock.currentTimeMillis())));
            return session.writeAsync(boundStatement, profile)
                    .thenRun(() -> alertingDisabledCache.invalidate(agentRollupId));
        }
    }

    private class AlertingDisabledCacheLoader implements AsyncCache.AsyncCacheLoader<String, Optional<Long>> {
        @Override
        public CompletableFuture<Optional<Long>> load(String agentRollupId) {
            BoundStatement boundStatement = readPS.bind()
                    .setString(0, agentRollupId);
            return session.readAsync(boundStatement, CassandraProfile.collector)
                    .thenApplyAsync(results -> {
                        Row row = results.one();
                        if (row == null) {
                            return Optional.<Long>empty();
                        }
                        Instant timestamp = row.getInstant(0);
                        return timestamp == null
                                ? Optional.<Long>empty()
                                : Optional.of(timestamp.toEpochMilli());
                    }, asyncExecutor)
                    .toCompletableFuture();
        }
    }
}
