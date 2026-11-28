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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import com.datastax.oss.driver.api.core.DefaultConsistencyLevel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import org.glowroot.central.CentralModule.CentralConfiguration;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledOnOs({OS.LINUX, OS.MAC})
public class DockerEntrypointTest {

    @TempDir
    Path tempDir;

    private Path entrypointScript;
    private Path propertiesFile;

    @BeforeEach
    public void setUp() throws Exception {
        Path basedir = Path.of(System.getProperty("basedir", ".")).toAbsolutePath().normalize();
        if (!Files.isRegularFile(basedir.resolve("docker-entrypoint.sh"))
                && Files.isRegularFile(basedir.resolve("central/docker-entrypoint.sh"))) {
            basedir = basedir.resolve("central");
        }
        entrypointScript = basedir.resolve("docker-entrypoint.sh");
        Path templateProperties = basedir.resolve("src/main/conf/glowroot-central.properties");
        assertThat(entrypointScript).isRegularFile();
        assertThat(templateProperties).isRegularFile();
        propertiesFile = tempDir.resolve("glowroot-central.properties");
        Files.copy(templateProperties, propertiesFile);
    }

    @Test
    public void shouldSupportSlashSeparatedReadWriteConsistencyLevel() throws Exception {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("CASSANDRA_CONTACT_POINTS", "cassandra-0.cassandra.svc,cassandra-1.cassandra.svc");
        env.put("CASSANDRA_CONSISTENCY_LEVEL", "LOCAL_ONE/LOCAL_QUORUM");
        env.put("CASSANDRA_SYMMETRIC_ENCRYPTION_KEY", "0123456789abcdef0123456789abcdef");

        runEntrypoint(env);

        CentralConfiguration config = CentralModule.getCentralConfiguration(tempDir.toFile());
        assertThat(config.cassandraContactPoint())
                .containsExactly("cassandra-0.cassandra.svc", "cassandra-1.cassandra.svc");
        assertThat(config.cassandraReadConsistencyLevel())
                .isEqualTo(DefaultConsistencyLevel.LOCAL_ONE);
        assertThat(config.cassandraWriteConsistencyLevel())
                .isEqualTo(DefaultConsistencyLevel.LOCAL_QUORUM);
        assertThat(config.cassandraSymmetricEncryptionKey())
                .isEqualTo("0123456789abcdef0123456789abcdef");
    }

    @Test
    public void shouldPreserveSpecialCharactersInPasswordsAndPaths() throws Exception {
        String complexPassword = " p@ss/w0rd&1=2#3!4|5\\6\\upsilon$HOME*?trailing\\ ";
        String jgroupsKeyPassword = "jg/key&pass|\\end\\";
        Path keystoreSecretFile = tempDir.resolve("jgroups-keystore-secret");
        Files.writeString(keystoreSecretFile, "file/secret&with\\backslash|pipe\n",
                StandardCharsets.UTF_8);

        Map<String, String> env = new LinkedHashMap<>();
        env.put("CASSANDRA_USERNAME", "glowroot/user&1");
        env.put("CASSANDRA_PASSWORD", complexPassword);
        env.put("UI_CONTEXT_PATH", "/glowroot/central");
        env.put("CASSANDRA_CONFIGURATION_FILE", "/etc/glowroot/datastax-driver.conf");
        env.put("CENTRAL_THREAD_POOL_MAX_SIZE", "75");
        env.put("JGROUPS_CONFIGURATION_FILE", "jgroups-tcp.xml");
        env.put("JGROUPS_SYM_ENCRYPT_ALGORITHM", "AES/CBC/PKCS5Padding");
        env.put("JGROUPS_SYM_ENCRYPT_KEYSTORE_NAME", "/etc/glowroot/jgroups.jceks");
        env.put("JGROUPS_SYM_ENCRYPT_KEYSTORE_PASSWORD_FILE", keystoreSecretFile.toString());
        env.put("JGROUPS_SYM_ENCRYPT_KEY_ALIAS", "my/alias&1");
        env.put("JGROUPS_SYM_ENCRYPT_KEY_PASSWORD", jgroupsKeyPassword);

        runEntrypoint(env);

        CentralConfiguration config = CentralModule.getCentralConfiguration(tempDir.toFile());
        assertThat(config.cassandraUsername()).isEqualTo("glowroot/user&1");
        assertThat(config.cassandraPassword()).isEqualTo(complexPassword);
        assertThat(config.uiContextPath()).isEqualTo("/glowroot/central");
        assertThat(config.cassandraConfigurationFile())
                .isEqualTo("/etc/glowroot/datastax-driver.conf");
        assertThat(config.threadPoolMaxSize()).isEqualTo(75);
        assertThat(config.jgroupsProperties())
                .containsEntry("jgroups.configurationFile", "jgroups-tcp.xml")
                .containsEntry("jgroups.symEncryptAlgorithm", "AES/CBC/PKCS5Padding")
                .containsEntry("jgroups.symEncryptKeystoreName", "/etc/glowroot/jgroups.jceks")
                .containsEntry("jgroups.symEncryptKeystorePassword",
                        "file/secret&with\\backslash|pipe")
                .containsEntry("jgroups.symEncryptKeyAlias", "my/alias&1")
                .containsEntry("jgroups.symEncryptKeyPassword", jgroupsKeyPassword);
    }

    @Test
    public void shouldPreserveMultilineAndControlCharactersAndRemainIdempotentOnRestart()
            throws Exception {
        String firstPass = "line1\nline2\r\n\tleadingTab";
        runEntrypoint(Map.of(
                "CASSANDRA_PASSWORD", firstPass,
                "CASSANDRA_CONSISTENCY_LEVEL", "ONE/ANY"));

        CentralConfiguration firstConfig = CentralModule.getCentralConfiguration(tempDir.toFile());
        assertThat(firstConfig.cassandraPassword()).isEqualTo(firstPass);
        assertThat(firstConfig.cassandraReadConsistencyLevel()).isEqualTo(DefaultConsistencyLevel.ONE);
        assertThat(firstConfig.cassandraWriteConsistencyLevel()).isEqualTo(DefaultConsistencyLevel.ANY);

        // Simulate container restart overwriting an already-populated glowroot-central.properties
        String secondPass = "updated/pass&2\\ok";
        runEntrypoint(Map.of(
                "CASSANDRA_PASSWORD", secondPass,
                "CASSANDRA_CONSISTENCY_LEVEL", "QUORUM"));

        CentralConfiguration secondConfig = CentralModule.getCentralConfiguration(tempDir.toFile());
        assertThat(secondConfig.cassandraPassword()).isEqualTo(secondPass);
        assertThat(secondConfig.cassandraReadConsistencyLevel())
                .isEqualTo(DefaultConsistencyLevel.QUORUM);
        assertThat(secondConfig.cassandraWriteConsistencyLevel())
                .isEqualTo(DefaultConsistencyLevel.QUORUM);
    }

    @Test
    public void shouldLeavePropertiesUntouchedWhenNoEnvVarsSet() throws Exception {
        byte[] before = Files.readAllBytes(propertiesFile);

        runEntrypoint(Collections.emptyMap());

        byte[] after = Files.readAllBytes(propertiesFile);
        assertThat(after).isEqualTo(before);
    }

    private void runEntrypoint(Map<String, String> extraEnv) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("/bin/bash", entrypointScript.toString(), "true");
        pb.directory(tempDir.toFile());
        pb.redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.keySet().removeIf(k -> k.startsWith("CASSANDRA_")
                || k.startsWith("UI_")
                || k.startsWith("CENTRAL_")
                || k.startsWith("JGROUPS_"));
        env.putAll(extraEnv);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exitCode = process.waitFor();
        assertThat(exitCode).as("docker-entrypoint.sh output: %s", output).isZero();
    }
}
