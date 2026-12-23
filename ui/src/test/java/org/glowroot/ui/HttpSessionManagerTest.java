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
package org.glowroot.ui;

import java.io.Serializable;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import io.netty.handler.codec.http.HttpHeaderNames;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.glowroot.common.util.Clock;
import org.glowroot.common2.config.ImmutableEmbeddedWebConfig;
import org.glowroot.common2.config.ImmutableLdapConfig;
import org.glowroot.common2.config.ImmutableUserConfig;
import org.glowroot.common2.config.UserConfig;
import org.glowroot.common2.repo.ConfigRepository;
import org.glowroot.common2.repo.util.LazySecretKey;
import org.glowroot.ui.CommonHandler.CommonResponse;
import org.glowroot.ui.HttpSessionManager.Authentication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class HttpSessionManagerTest {

    private ConfigRepository configRepository;
    private LayoutService layoutService;
    private HttpSessionManager httpSessionManager;

    @BeforeEach
    public void beforeEachTest() throws Exception {
        configRepository = mock(ConfigRepository.class);
        layoutService = mock(LayoutService.class);
        when(configRepository.getLdapConfig()).thenReturn(CompletableFuture.completedFuture(
                ImmutableLdapConfig.builder()
                        .host("127.0.0.1")
                        .port(1)
                        .build()));
        when(configRepository.getLazySecretKey()).thenReturn(mock(LazySecretKey.class));
        SessionMapFactory sessionMapFactory = new SessionMapFactory() {
            @Override
            public <V extends Serializable> ConcurrentMap<String, V> create() {
                return new ConcurrentHashMap<String, V>();
            }
        };
        httpSessionManager = new HttpSessionManager(false, false, configRepository,
                mock(Clock.class), layoutService, sessionMapFactory);
    }

    @Test
    public void shouldRejectEmptyPasswordForLdapUser() throws Exception {
        // given
        when(configRepository.getUserConfigs())
                .thenReturn(CompletableFuture.completedFuture(Collections.<UserConfig>emptyList()));
        // when
        CommonResponse response = httpSessionManager.login("alice", "");
        // then
        assertThat(response.getContent()).isEqualTo("{\"incorrectLogin\":true}");
        assertThat(response.getHeaders().get(HttpHeaderNames.SET_COOKIE)).isNull();
    }

    @Test
    public void shouldRejectEmptyPasswordForConfiguredLdapUser() throws Exception {
        // given
        UserConfig userConfig = ImmutableUserConfig.builder()
                .username("alice")
                .ldap(true)
                .addRoles("Administrator")
                .build();
        when(configRepository.getUserConfigs()).thenReturn(
                CompletableFuture.completedFuture(Collections.singletonList(userConfig)));
        // when
        CommonResponse response = httpSessionManager.login("alice", "");
        // then
        assertThat(response.getContent()).isEqualTo("{\"incorrectLogin\":true}");
        assertThat(response.getHeaders().get(HttpHeaderNames.SET_COOKIE)).isNull();
    }

    @Test
    public void shouldAllowEmptyPasswordForLocalUserWithEmptyPasswordHash() throws Exception {
        // given
        UserConfig userConfig = ImmutableUserConfig.builder()
                .username("localuser")
                .ldap(false)
                .passwordHash("")
                .addRoles("Administrator")
                .build();
        when(configRepository.getUserConfigs()).thenReturn(
                CompletableFuture.completedFuture(Collections.singletonList(userConfig)));
        doReturn(CompletableFuture.completedFuture(ImmutableEmbeddedWebConfig.builder().build()))
                .when(configRepository).getWebConfig();
        when(layoutService.getLayoutJson(any(Authentication.class))).thenReturn("{}");
        // when
        CommonResponse response = httpSessionManager.login("localuser", "");
        // then
        assertThat(response.getContent()).isEqualTo("{}");
        assertThat(response.getHeaders().get(HttpHeaderNames.SET_COOKIE))
                .startsWith("GLOWROOT_SESSION_ID=");
    }
}
