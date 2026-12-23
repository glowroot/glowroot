/*
 * Copyright 2015-2018 the original author or authors.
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

import java.io.File;
import java.net.InetAddress;
import java.util.Arrays;

import javax.mail.Message;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.glowroot.common.live.LiveAggregateRepository;
import org.glowroot.common2.config.ImmutableEmbeddedAdminGeneralConfig;
import org.glowroot.common2.repo.ConfigRepository;
import org.glowroot.common2.repo.RepoAdmin;
import org.glowroot.common2.repo.util.HttpClient;
import org.glowroot.common2.repo.util.LazySecretKey;
import org.glowroot.common2.repo.util.MailService;
import org.glowroot.ui.AdminJsonService.SmtpConfigDto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

public class AdminJsonServiceTest {

    private MockMailService mailService;
    private HttpClient httpClient;
    private ConfigRepository configRepository;
    private AdminJsonService adminJsonService;

    @BeforeEach
    public void beforeEachTest() {
        mailService = new MockMailService();
        httpClient = mock(HttpClient.class);
        configRepository = mock(ConfigRepository.class);
        when(configRepository.getEmbeddedAdminGeneralConfig())
                .thenReturn(ImmutableEmbeddedAdminGeneralConfig.builder().build());
        adminJsonService = new AdminJsonService(false, false, false, Arrays.asList(new File(".")),
                configRepository, mock(RepoAdmin.class), mock(LiveAggregateRepository.class),
                mailService, httpClient);
    }

    @Test
    public void testWithoutDefaults() throws Exception {
        // given
        SmtpConfigDto configDto = ImmutableSmtpConfigDto.builder()
                .host("localhost")
                .username("")
                .passwordExists(false)
                .fromEmailAddress("from@example.org")
                .fromDisplayName("From Example")
                .version("1234")
                .testEmailRecipient("to@example.org")
                .build();
        // when
        adminJsonService.sendTestEmail(configDto);
        // then
        Message message = mailService.getMessage();
        assertThat(message.getFrom()[0].toString()).isEqualTo("From Example <from@example.org>");
        assertThat(message.getRecipients(Message.RecipientType.TO)[0].toString())
                .isEqualTo("to@example.org");
        assertThat(message.getSubject()).isEqualTo("[Glowroot] Test email - resolved");
        assertThat(message.getContent()).isEqualTo("");
    }

    @Test
    public void testWithDefaultFrom() throws Exception {
        // given
        SmtpConfigDto configDto = ImmutableSmtpConfigDto.builder()
                .host("localhost")
                .username("")
                .passwordExists(false)
                .fromEmailAddress("")
                .fromDisplayName("From Example")
                .version("1234")
                .testEmailRecipient("to@example.org")
                .build();
        // when
        adminJsonService.sendTestEmail(configDto);
        // then
        Message message = mailService.getMessage();
        String localHostname = InetAddress.getLocalHost().getHostName();
        assertThat(message.getFrom()[0].toString())
                .isEqualTo("From Example <glowroot@" + localHostname + ">");
        assertThat(message.getRecipients(Message.RecipientType.TO)[0].toString())
                .isEqualTo("to@example.org");
        assertThat(message.getSubject()).isEqualTo("[Glowroot] Test email - resolved");
        assertThat(message.getContent()).isEqualTo("");
    }

    @Test
    public void testWithDefaultFromAndDefaultDisplayName() throws Exception {
        // given
        SmtpConfigDto configDto = ImmutableSmtpConfigDto.builder()
                .host("localhost")
                .username("")
                .passwordExists(false)
                .fromEmailAddress("")
                .fromDisplayName("")
                .version("1234")
                .testEmailRecipient("to@example.org")
                .build();
        // when
        adminJsonService.sendTestEmail(configDto);
        // then
        Message message = mailService.getMessage();
        String localHostname = InetAddress.getLocalHost().getHostName();
        assertThat(message.getFrom()[0].toString())
                .isEqualTo("Glowroot <glowroot@" + localHostname + ">");
        assertThat(message.getRecipients(Message.RecipientType.TO)[0].toString())
                .isEqualTo("to@example.org");
        assertThat(message.getSubject()).isEqualTo("[Glowroot] Test email - resolved");
        assertThat(message.getContent()).isEqualTo("");
    }

    @Test
    public void testWithLocalhostAsHttpProxyTestUrl() throws Exception {
        // given
        AdminJsonService.HttpProxyConfigDto configDto = ImmutableHttpProxyConfigDto.builder()
                .host("localhost")
                .username("")
                .passwordExists(false)
                .testUrl("http://127.0.0.1:3000/")
                .version("1234")
                .build();
        // when
        String ret = adminJsonService.testHttpProxy(configDto);
        // then
        assertThat(ret).isEqualTo("{\"error\":true,\"message\":\"Invalid url, invalid host\"}");
    }

    @Test
    public void testWithGoogleAsHttpProxyTestUrl() throws Exception {
        // given
        AdminJsonService.HttpProxyConfigDto configDto = ImmutableHttpProxyConfigDto.builder()
                .host("localhost")
                .username("")
                .passwordExists(false)
                .testUrl("https://www.google.com/")
                .version("1234")
                .build();
        // when
        String ret = adminJsonService.testHttpProxy(configDto);
        // then
        verify(httpClient).getWithHttpProxyConfigOverride(eq("https://www.google.com/"), any(), isNull());
    }

    @Test
    public void shouldRejectEmptyPasswordInTestLdap() throws Exception {
        // given
        when(configRepository.getLazySecretKey()).thenReturn(mock(LazySecretKey.class));
        AdminJsonService.LdapConfigDto configDto = ImmutableLdapConfigDto.builder()
                .host("127.0.0.1")
                .port(1)
                .ssl(false)
                .username("")
                .passwordExists(false)
                .userBaseDn("ou=users,dc=example,dc=com")
                .userSearchFilter("(uid={0})")
                .groupBaseDn("ou=groups,dc=example,dc=com")
                .groupSearchFilter("(member={0})")
                .authTestUsername("alice")
                .authTestPassword("")
                .version("1234")
                .build();
        // when
        String ret = adminJsonService.testLdap(configDto);
        // then
        assertThat(ret).contains("\"error\":true");
        assertThat(ret).contains("Password cannot be empty");
    }

    static class MockMailService extends MailService {

        private Message msg;

        @Override
        public void send(Message msg) {
            this.msg = msg;
        }

        public Message getMessage() {
            return msg;
        }
    }
}
