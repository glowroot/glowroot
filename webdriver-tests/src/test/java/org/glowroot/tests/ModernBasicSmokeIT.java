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
package org.glowroot.tests;

import java.util.Set;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.base.Stopwatch;
import com.google.common.collect.Sets;
import org.junit.jupiter.api.BeforeAll;
import org.junitpioneer.jupiter.RetryingTest;
import org.openqa.selenium.By;
import org.openqa.selenium.StaleElementReferenceException;

import org.glowroot.tests.jvm.JvmSidebar;

import static java.util.concurrent.TimeUnit.HOURS;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.openqa.selenium.By.cssSelector;
import static org.openqa.selenium.By.id;
import static org.openqa.selenium.By.xpath;

/**
 * First-slice Selenium smoke against the React UI at {@code /modern}.
 * Uses React-compatible selectors (no Angular {@code gt-display}/{@code ng-*} attributes).
 * Always targets {@code /modern} regardless of {@code glowroot.internal.webdriver.useModern}.
 */
public class ModernBasicSmokeIT extends WebDriverIT {

    @BeforeAll
    public static void setUp() throws Exception {
        String content = httpGet("http://localhost:" + getUiPort()
                + "/backend/config/transaction?agent-id=" + agentId);
        JsonNode responseNode = new ObjectMapper().readTree(content);
        String version = responseNode.get("config").get("version").asText();
        httpPost("http://localhost:" + getUiPort()
                + "/backend/config/transaction?agent-id=" + agentId,
                "{\"slowThresholdMillis\":0,\"profilingIntervalMillis\":10,"
                        + "\"captureThreadStats\":false,\"version\":\"" + version + "\"}");
        for (int i = 0; i < 3; i++) {
            container.executeNoExpectedTrace(JdbcServlet.class);
            container.executeNoExpectedTrace(ErrorServlet.class);
        }
        Stopwatch stopwatch = Stopwatch.createStarted();
        Set<String> transactionNames = Sets.newHashSet();
        while (stopwatch.elapsed(SECONDS) < 30) {
            long from = System.currentTimeMillis() - HOURS.toMillis(2);
            long to = from + HOURS.toMillis(4);
            content = httpGet("http://localhost:" + getUiPort()
                    + "/backend/transaction/summaries?agent-rollup-id=" + agentId
                    + "&transaction-type=Web&from=" + from + "&to=" + to
                    + "&sort-order=total-time&limit=10");
            responseNode = new ObjectMapper().readTree(content);
            for (JsonNode transactionNode : responseNode.get("transactions")) {
                transactionNames.add(transactionNode.get("transactionName").asText());
            }
            if (transactionNames.contains("/jdbcservlet")
                    && transactionNames.contains("/errorservlet")) {
                break;
            }
            MILLISECONDS.sleep(10);
        }
        if (!transactionNames.contains("/jdbcservlet")
                || !transactionNames.contains("/errorservlet")) {
            throw new AssertionError("Timed out waiting for /jdbcservlet and /errorservlet to both"
                    + " show up in sidebar");
        }
    }

    private App modernApp() throws Exception {
        return new App(driver, "http://localhost:" + getUiPort(), true);
    }

    private void assertModernUrl() {
        assertTrue(driver.getCurrentUrl().contains("/modern/"),
                "expected /modern/ URL, got: " + driver.getCurrentUrl());
    }

    private void waitUntilMainNotOnlyLoading() {
        // React pages use PageSpinner (SVG .animate-spin), not the classic "Loading..." text.
        // Layout shell text is present during load, so require the spinner to be gone.
        Stopwatch stopwatch = Stopwatch.createStarted();
        while (stopwatch.elapsed(TimeUnit.SECONDS) < 30) {
            try {
                boolean spinnerVisible =
                        !driver.findElements(cssSelector("main svg.animate-spin")).isEmpty();
                if (!spinnerVisible) {
                    String mainText = driver.findElement(By.tagName("main")).getText().trim();
                    if (!mainText.isEmpty() && !mainText.equals("Loading...")) {
                        return;
                    }
                }
            } catch (StaleElementReferenceException e) {
                // DOM updated mid-read; retry.
            }
            try {
                MILLISECONDS.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
        throw new AssertionError("main still showing PageSpinner / Loading... after 30s");
    }

    @RetryingTest(maxAttempts = 3)
    public void shouldSmokeTransactionPages() throws Exception {
        App app = modernApp();
        GlobalNavbar globalNavbar = globalNavbar();

        app.open();
        assertModernUrl();

        waitFor(xpath("//a[contains(., 'All Web Transactions')]"));
        // default sort is total time (%)
        waitFor(xpath("//a[contains(., 'All Web Transactions')][contains(., '%')]"));

        clickWithWait(id("gtSidebarSortBy"));
        clickWithWait(xpath("//button[normalize-space()='By average time']"));
        waitFor(xpath("//a[contains(., 'All Web Transactions')][contains(., 'ms')]"));

        clickWithWait(id("gtSidebarSortBy"));
        clickWithWait(xpath("//button[normalize-space()='By throughput (per min)']"));
        waitFor(xpath("//a[contains(., 'All Web Transactions')][contains(., '/min')]"));

        clickWithWait(id("gtSidebarSortBy"));
        clickWithWait(xpath("//button[normalize-space()='By total time (%)']"));
        waitFor(xpath("//a[contains(., 'All Web Transactions')][contains(., '%')]"));

        clickPartialLinkWithWait("/jdbcservlet");
        waitFor(xpath("//a[contains(., '/jdbcservlet')]"));

        globalNavbar.clickErrorsLink();
        assertModernUrl();
        waitFor(xpath("//a[contains(., 'All Web Transactions')]"));
        clickPartialLinkWithWait("/errorservlet");
    }

    @RetryingTest(maxAttempts = 3)
    public void shouldSmokeNavbarJvmReportingAndGears() throws Exception {
        App app = modernApp();
        GlobalNavbar globalNavbar = globalNavbar();
        JvmSidebar jvmSidebar = new JvmSidebar(driver);

        app.open();
        assertModernUrl();

        globalNavbar.clickJvmLink();
        assertModernUrl();
        waitUntilMainNotOnlyLoading();
        jvmSidebar.clickEnvironmentLink();
        assertTrue(driver.getCurrentUrl().contains("/modern/jvm/environment"));
        waitUntilMainNotOnlyLoading();

        jvmSidebar.clickThreadDumpLink();
        assertTrue(driver.getCurrentUrl().contains("/modern/jvm/thread-dump"));
        waitUntilMainNotOnlyLoading();

        jvmSidebar.clickForceGcLink();
        assertTrue(driver.getCurrentUrl().contains("/modern/jvm/force-gc"));
        waitUntilMainNotOnlyLoading();
        if (!driver.findElements(xpath("//button[normalize-space()='Force GC']")).isEmpty()) {
            clickWithWait(xpath("//button[normalize-space()='Force GC']"));
            waitFor(xpath("//*[contains(normalize-space(),'Success')]"));
        }

        globalNavbar.clickReportingLink();
        assertTrue(driver.getCurrentUrl().contains("/modern/report/ad-hoc"));
        waitUntilMainNotOnlyLoading();

        globalNavbar.clickConfigLink();
        assertTrue(driver.getCurrentUrl().contains("/modern/config/"));
        waitUntilMainNotOnlyLoading();

        app.open("/config/transaction");
        assertTrue(driver.getCurrentUrl().contains("/modern/config/transaction"));
        waitUntilMainNotOnlyLoading();
        waitFor(xpath("//*[contains(normalize-space(),'Slow threshold')]"));

        globalNavbar.clickAdminConfigLink();
        assertTrue(driver.getCurrentUrl().contains("/modern/admin/"));
        waitUntilMainNotOnlyLoading();

        app.open("/admin/general");
        assertTrue(driver.getCurrentUrl().contains("/modern/admin/general"));
        waitUntilMainNotOnlyLoading();
    }
}
