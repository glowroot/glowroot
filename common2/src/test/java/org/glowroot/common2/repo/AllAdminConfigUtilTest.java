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
package org.glowroot.common2.repo;

import java.util.concurrent.CompletableFuture;
import javax.crypto.SecretKey;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.glowroot.common.util.ObjectMappers;
import org.glowroot.common2.config.AllCentralAdminConfig;
import org.glowroot.common2.config.ImmutableAllCentralAdminConfig;
import org.glowroot.common2.config.ImmutableHttpProxyConfig;
import org.glowroot.common2.config.ImmutableLdapConfig;
import org.glowroot.common2.config.ImmutableSmtpConfig;
import org.glowroot.common2.repo.util.Encryption;
import org.glowroot.common2.repo.util.LazySecretKey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

public class AllAdminConfigUtilTest {

    private final ObjectMapper mapper = ObjectMappers.create();

    private ConfigRepository configRepository;
    private LazySecretKey lazySecretKey;

    @BeforeEach
    public void setUp() throws Exception {
        configRepository = mock(ConfigRepository.class);
        lazySecretKey = mock(LazySecretKey.class);
        SecretKey secretKey = Encryption.generateNewKey();
        when(lazySecretKey.getExisting()).thenReturn(secretKey);
        when(lazySecretKey.getOrCreate()).thenReturn(secretKey);
        when(configRepository.getLazySecretKey()).thenReturn(lazySecretKey);
        when(configRepository.getSmtpConfig()).thenReturn(CompletableFuture.completedFuture(
                ImmutableSmtpConfig.builder().encryptedPassword("existing-smtp-enc").build()));
        when(configRepository.getHttpProxyConfig()).thenReturn(CompletableFuture.completedFuture(
                ImmutableHttpProxyConfig.builder().encryptedPassword("existing-proxy-enc")
                        .build()));
        when(configRepository.getLdapConfig()).thenReturn(CompletableFuture.completedFuture(
                ImmutableLdapConfig.builder().encryptedPassword("existing-ldap-enc").build()));
    }

    @Test
    public void shouldRemovePlainPasswordsAndEncryptForCentralAdminConfig() throws Exception {
        // given
        String adminDefaultJson = "{"
                + "\"smtp\":{\"host\":\"smtp.example.com\",\"password\":\"smtp-secret\"},"
                + "\"httpProxy\":{\"host\":\"proxy.example.com\",\"password\":\"proxy-secret\"},"
                + "\"ldap\":{\"host\":\"ldap.example.com\",\"password\":\"ldap-secret\"},"
                + "\"users\":[{\"username\":\"alice\",\"password\":\"user-secret\"}]"
                + "}";
        JsonNode rootNode = mapper.readTree(adminDefaultJson);

        // when
        AllAdminConfigUtil.updatePasswords(rootNode, configRepository);
        AllCentralAdminConfig config =
                mapper.treeToValue(rootNode, ImmutableAllCentralAdminConfig.class);

        // then
        assertThat(rootNode.get("smtp").has("password")).isFalse();
        assertThat(rootNode.get("httpProxy").has("password")).isFalse();
        assertThat(rootNode.get("ldap").has("password")).isFalse();
        assertThat(rootNode.get("users").get(0).has("password")).isFalse();

        assertThat(Encryption.decrypt(config.smtp().encryptedPassword(), lazySecretKey))
                .isEqualTo("smtp-secret");
        assertThat(Encryption.decrypt(config.httpProxy().encryptedPassword(), lazySecretKey))
                .isEqualTo("proxy-secret");
        assertThat(Encryption.decrypt(config.ldap().encryptedPassword(), lazySecretKey))
                .isEqualTo("ldap-secret");
        assertThat(PasswordHash.validatePassword("user-secret",
                config.users().get(0).passwordHash())).isTrue();
    }

    @Test
    public void shouldPreserveExistingEncryptedPasswordsWhenPasswordOmittedOrNull()
            throws Exception {
        // given
        String json = "{"
                + "\"smtp\":{\"host\":\"smtp.example.com\"},"
                + "\"httpProxy\":{\"host\":\"proxy.example.com\",\"password\":null},"
                + "\"ldap\":{\"host\":\"ldap.example.com\",\"encryptedPassword\":\"custom-enc\"},"
                + "\"users\":[{\"username\":\"alice\",\"password\":null}]"
                + "}";
        JsonNode rootNode = mapper.readTree(json);

        // when
        AllAdminConfigUtil.updatePasswords(rootNode, configRepository);
        AllCentralAdminConfig config =
                mapper.treeToValue(rootNode, ImmutableAllCentralAdminConfig.class);

        // then
        assertThat(config.smtp().encryptedPassword()).isEqualTo("existing-smtp-enc");
        assertThat(config.httpProxy().encryptedPassword()).isEqualTo("existing-proxy-enc");
        assertThat(config.ldap().encryptedPassword()).isEqualTo("custom-enc");
        assertThat(config.users().get(0).passwordHash()).isEmpty();
        verifyNoInteractions(lazySecretKey);
    }

    @Test
    public void shouldClearPasswordWithoutRequiringEncryptionKeyWhenEmptyString() throws Exception {
        // given
        LazySecretKey missingKey = mock(LazySecretKey.class);
        when(missingKey.getOrCreate())
                .thenThrow(new LazySecretKey.SymmetricEncryptionKeyMissingException());
        when(configRepository.getLazySecretKey()).thenReturn(missingKey);
        String json = "{"
                + "\"smtp\":{\"host\":\"smtp.example.com\",\"password\":\"\"},"
                + "\"httpProxy\":{\"host\":\"proxy.example.com\",\"password\":\"\"},"
                + "\"ldap\":{\"host\":\"ldap.example.com\",\"password\":\"\"}"
                + "}";
        JsonNode rootNode = mapper.readTree(json);

        // when
        AllAdminConfigUtil.updatePasswords(rootNode, configRepository);
        AllCentralAdminConfig config =
                mapper.treeToValue(rootNode, ImmutableAllCentralAdminConfig.class);

        // then
        assertThat(config.smtp().encryptedPassword()).isEmpty();
        assertThat(config.httpProxy().encryptedPassword()).isEmpty();
        assertThat(config.ldap().encryptedPassword()).isEmpty();
        verifyNoInteractions(missingKey);
    }

    @Test
    public void shouldRemoveEncryptedPasswordsWhenSerializingForUi() throws Exception {
        // given
        AllCentralAdminConfig config = ImmutableAllCentralAdminConfig.builder()
                .smtp(ImmutableSmtpConfig.builder().host("smtp.example.com")
                        .encryptedPassword("enc1").build())
                .httpProxy(ImmutableHttpProxyConfig.builder().host("proxy.example.com")
                        .encryptedPassword("enc2").build())
                .ldap(ImmutableLdapConfig.builder().host("ldap.example.com")
                        .encryptedPassword("enc3").build())
                .build();
        ObjectNode rootNode = mapper.valueToTree(config);

        // when
        AllAdminConfigUtil.removePasswords(rootNode);

        // then
        assertThat(rootNode.get("smtp").has("encryptedPassword")).isFalse();
        assertThat(rootNode.get("httpProxy").has("encryptedPassword")).isFalse();
        assertThat(rootNode.get("ldap").has("encryptedPassword")).isFalse();
    }
}
