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

import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;

import com.datastax.oss.driver.api.core.cql.AsyncResultSet;
import com.datastax.oss.driver.api.core.cql.BoundStatement;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.Row;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import org.glowroot.central.util.Session;
import org.glowroot.common2.repo.CassandraProfile;
import org.glowroot.wire.api.model.CollectorServiceOuterClass.InitMessage.Environment;
import org.glowroot.wire.api.model.CollectorServiceOuterClass.InitMessage.Environment.HostInfo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class EnvironmentDaoTest {

    private Session session;
    private EnvironmentDao environmentDao;

    @BeforeEach
    public void setUp() throws Exception {
        session = mock(Session.class);
        when(session.prepare(anyString())).thenAnswer(invocation -> {
            PreparedStatement ps = mock(PreparedStatement.class);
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

        environmentDao = new EnvironmentDao(session);
    }

    @Test
    public void cachesEnvironmentReads() {
        Environment env = Environment.newBuilder()
                .setHostInfo(HostInfo.newBuilder().setHostname("host1"))
                .build();
        Row row = mock(Row.class);
        when(row.getByteBuffer(0)).thenReturn(ByteBuffer.wrap(env.toByteArray()));
        AsyncResultSet results = mock(AsyncResultSet.class);
        when(results.one()).thenReturn(row);
        when(session.readAsync(any(BoundStatement.class), any()))
                .thenReturn(CompletableFuture.completedFuture(results));

        Environment first = environmentDao.read("agent1", CassandraProfile.collector)
                .toCompletableFuture().join();
        Environment second = environmentDao.read("agent1", CassandraProfile.collector)
                .toCompletableFuture().join();

        assertThat(first).isEqualTo(env);
        assertThat(second).isEqualTo(env);
        verify(session, times(1)).readAsync(any(BoundStatement.class), any());
    }

    @Test
    public void cachesMissingEnvironmentAndInvalidatesOnStore() {
        Environment env = Environment.newBuilder()
                .setHostInfo(HostInfo.newBuilder().setHostname("host2"))
                .build();
        AsyncResultSet emptyResults = mock(AsyncResultSet.class);
        when(emptyResults.one()).thenReturn(null);

        Row row = mock(Row.class);
        when(row.getByteBuffer(0)).thenReturn(ByteBuffer.wrap(env.toByteArray()));
        AsyncResultSet populatedResults = mock(AsyncResultSet.class);
        when(populatedResults.one()).thenReturn(row);

        when(session.readAsync(any(BoundStatement.class), any()))
                .thenReturn(CompletableFuture.completedFuture(emptyResults))
                .thenReturn(CompletableFuture.completedFuture(populatedResults));

        assertThat(environmentDao.read("agent2", CassandraProfile.collector)
                .toCompletableFuture().join()).isNull();
        assertThat(environmentDao.read("agent2", CassandraProfile.collector)
                .toCompletableFuture().join()).isNull();
        verify(session, times(1)).readAsync(any(BoundStatement.class), any());

        environmentDao.store("agent2", env).toCompletableFuture().join();

        Environment afterStore = environmentDao.read("agent2", CassandraProfile.collector)
                .toCompletableFuture().join();
        assertThat(afterStore).isEqualTo(env);
        verify(session, times(2)).readAsync(any(BoundStatement.class), any());
    }
}
