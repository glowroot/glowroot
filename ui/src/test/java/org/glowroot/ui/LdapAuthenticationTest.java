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

import org.junit.jupiter.api.Test;

import org.glowroot.common2.config.ImmutableLdapConfig;
import org.glowroot.common2.config.LdapConfig;
import org.glowroot.common2.repo.util.LazySecretKey;
import org.glowroot.ui.LdapAuthentication.AuthenticationException;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

public class LdapAuthenticationTest {

    private static final LdapConfig LDAP_CONFIG = ImmutableLdapConfig.builder()
            .host("127.0.0.1")
            .port(1)
            .build();

    @Test
    public void shouldRejectEmptyPassword() {
        assertThatThrownBy(() -> LdapAuthentication.authenticateAndGetLdapGroupDns(
                "alice", "", LDAP_CONFIG, null, mock(LazySecretKey.class)))
                .isInstanceOf(AuthenticationException.class)
                .hasMessage("Password cannot be empty");
    }

    @Test
    public void shouldRejectEmptyUsername() {
        assertThatThrownBy(() -> LdapAuthentication.authenticateAndGetLdapGroupDns(
                "", "secret", LDAP_CONFIG, null, mock(LazySecretKey.class)))
                .isInstanceOf(AuthenticationException.class)
                .hasMessage("Username cannot be empty");
    }
}
