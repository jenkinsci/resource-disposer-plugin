/*
 * The MIT License
 *
 * Copyright (c) 2015 Red Hat, Inc.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */
package org.jenkinsci.plugins.resourcedisposer;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyCollectionOf;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.iterableWithSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.collection.IsEmptyCollection.empty;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.util.OneShotEvent;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.Serial;
import java.lang.reflect.Field;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import jenkins.model.Jenkins;
import org.htmlunit.FailingHttpStatusCodeException;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class AsyncResourceDisposerTest {

    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule j) {
        this.j = j;
    }

    @Test
    void disposeImmediately() throws Throwable {
        AsyncResourceDisposer disposer = AsyncResourceDisposer.get();

        Disposable disposable = new SuccessfulDisposable();

        disposer.disposeAndWait(disposable).get();

        assertThat(disposer.getBacklog(), empty());
        assertFalse(disposer.isActivated());
    }

    @Test
    void neverDispose() throws Throwable {
        AsyncResourceDisposer disposer = AsyncResourceDisposer.get();

        final IOException error = new IOException("to be thrown");

        Disposable disposable = new ThrowDisposable(error);

        AsyncResourceDisposer.WorkItem item =
                disposer.disposeAndWait(disposable).get();

        Set<AsyncResourceDisposer.WorkItem> remaining = disposer.getBacklog();
        assertEquals(1, remaining.size());
        assertThat(remaining.iterator().next(), equalTo(item));
        assertEquals(error, ((Disposable.State.Thrown) item.getLastState()).getCause());

        assertThat(disposer.getBacklog(), not(empty()));

        int itemId = item.getId();
        HtmlPage page = j.createWebClient().goTo(disposer.getUrl());
        page = page.getFormByName("stop-tracking-" + itemId)
                .getInputByName("submit")
                .click();
        assertThat(
                page.getWebResponse().getContentAsString(),
                containsString(disposer.getDisplayName())); // Redirected back

        assertThat(disposer.getBacklog(), emptyCollectionOf(AsyncResourceDisposer.WorkItem.class));
    }

    @Test
    void postponedDisposal() throws Throwable {
        AsyncResourceDisposer disposer = AsyncResourceDisposer.get();

        StatefulDisposable disposable = new StatefulDisposable(
                Disposable.State.TO_DISPOSE, Disposable.State.TO_DISPOSE, Disposable.State.PURGED);

        disposer.disposeAndWait(disposable).get();
        disposer.rescheduleAndWait();
        disposer.rescheduleAndWait();

        assertThat(disposer.getBacklog(), empty());
        assertEquals(3, disposable.getInvocationCount());
    }

    @Test
    void combined() throws Throwable {
        AsyncResourceDisposer disposer = AsyncResourceDisposer.get();

        Disposable noProblem = new SuccessfulDisposable();

        final IOException error = new IOException("to be thrown");
        Disposable problem = new ThrowDisposable(error);

        StatefulDisposable postponed = new StatefulDisposable(
                Disposable.State.TO_DISPOSE, Disposable.State.TO_DISPOSE, Disposable.State.PURGED);

        disposer.disposeAndWait(noProblem).get();
        disposer.disposeAndWait(problem).get();
        disposer.disposeAndWait(noProblem).get();
        disposer.disposeAndWait(postponed).get();

        disposer.rescheduleAndWait();
        disposer.rescheduleAndWait();

        // verify(problem, atLeast(3)).dispose();
        assertEquals(3, postponed.getInvocationCount());
        assertEquals(1, disposer.getBacklog().size());
        assertEquals(problem, disposer.getBacklog().iterator().next().getDisposable());
    }

    @Test
    void showProblems() throws Exception {
        AsyncResourceDisposer disposer = AsyncResourceDisposer.get();

        disposer.dispose(new FailingDisposable());

        Thread.sleep(1000);

        JenkinsRule.WebClient wc = j.createWebClient();

        assertFalse(disposer.isActivated());
        HtmlPage manage = wc.goTo("manage");
        assertThat(
                manage.asNormalizedText(),
                not(containsString("There are resources Jenkins was not able to dispose automatically")));

        setInternalState(disposer.getBacklog().iterator().next(), "registered", new Date(0)); // Make it decades old

        assertTrue(disposer.isActivated());
        manage = wc.goTo("manage");
        assertThat(
                manage.asNormalizedText(),
                containsString("There are resources Jenkins was not able to dispose automatically"));
        HtmlPage report = wc.goTo(disposer.getUrl());
        assertThat(report.asNormalizedText(), containsString("Failing disposable"));
        assertThat(report.asNormalizedText(), containsString("IOException: Unable to dispose"));
    }

    @Test
    void collapseSameDisposables() {
        AsyncResourceDisposer disposer = AsyncResourceDisposer.get();

        // Identical insatnces collapses
        FailingDisposable fd = new FailingDisposable();
        disposer.dispose(fd);
        assertThat(disposer.getBacklog(), iterableWithSize(1));
        disposer.dispose(fd);
        assertThat(disposer.getBacklog(), iterableWithSize(1));

        // Equal instances collapses
        disposer.dispose(new SameDisposable());
        assertThat(disposer.getBacklog(), iterableWithSize(2));
        disposer.dispose(new SameDisposable());
        disposer.dispose(new SameDisposable());
        disposer.dispose(new SameDisposable());
        assertThat(disposer.getBacklog(), iterableWithSize(2));

        // Not-equal implementations does not collapse
        FailingDisposable otherFailingDisposable = new FailingDisposable();
        disposer.dispose(otherFailingDisposable);
        assertThat(disposer.getBacklog(), iterableWithSize(3));
        disposer.dispose(otherFailingDisposable);
        assertThat(disposer.getBacklog(), iterableWithSize(3));
    }

    @Test
    @Issue("SECURITY-997")
    void security997() throws Exception {
        AsyncResourceDisposer disposer = AsyncResourceDisposer.get();

        j.jenkins.setCrumbIssuer(null);
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        MockAuthorizationStrategy mas = new MockAuthorizationStrategy();
        mas.grant(Jenkins.READ).everywhere().to("user");
        mas.grant(Jenkins.ADMINISTER).everywhere().to("admin");
        j.jenkins.setAuthorizationStrategy(mas);

        String actionUrl = disposer.getUrl() + "/stopTracking/?id=42";
        JenkinsRule.WebClient uwc = j.createWebClient().login("user", "user");

        String url = disposer.getUrl();
        FailingHttpStatusCodeException ex = assertThrows(FailingHttpStatusCodeException.class, () -> uwc.goTo(url));
        assertEquals(HttpServletResponse.SC_FORBIDDEN, ex.getResponse().getStatusCode());

        WebRequest wr = new WebRequest(new URL(j.getURL() + actionUrl), HttpMethod.POST);
        ex = assertThrows(FailingHttpStatusCodeException.class, () -> uwc.getPage(wr));
        assertEquals(HttpServletResponse.SC_FORBIDDEN, ex.getResponse().getStatusCode());

        ex = assertThrows(FailingHttpStatusCodeException.class, () -> uwc.goTo(actionUrl));
        // Newer jenkins/stapler version reversed the order of checks apparently
        int statusCode = ex.getResponse().getStatusCode();
        assertThat(
                statusCode,
                anyOf(equalTo(HttpServletResponse.SC_METHOD_NOT_ALLOWED), equalTo(HttpServletResponse.SC_FORBIDDEN)));

        JenkinsRule.WebClient awc = j.createWebClient().login("admin", "admin");
        awc.goTo(disposer.getUrl());
        awc.getPage(new WebRequest(new URL(j.getURL() + actionUrl), HttpMethod.POST));

        ex = assertThrows(FailingHttpStatusCodeException.class, () -> awc.goTo(actionUrl));
        assertEquals(HttpServletResponse.SC_METHOD_NOT_ALLOWED, ex.getResponse().getStatusCode());
    }

    @Test
    void concurrentDisposablesAreThrottled() throws InterruptedException {
        AsyncResourceDisposer disposer = AsyncResourceDisposer.get();

        final int MPS = AsyncResourceDisposer.MAXIMUM_POOL_SIZE;

        // Almost fill the pool
        for (int i = 0; i < MPS - 1; i++) {
            disposer.dispose(new BlockingDisposable());
        }

        Thread.sleep(1000);

        assertThat(getActive(disposer).size(), equalTo(MPS - 1));
        assertThat(disposer.getBacklog().size(), equalTo(MPS - 1));
        disposer.dispose(new BlockingDisposable());
        Thread.sleep(500);
        assertThat(getActive(disposer).size(), equalTo(MPS));
        assertThat(disposer.getBacklog().size(), equalTo(MPS));
        disposer.dispose(new BlockingDisposable());
        Thread.sleep(500);
        assertThat(getActive(disposer).size(), equalTo(MPS));
        assertThat(disposer.getBacklog().size(), equalTo(MPS + 1));

        getActive(disposer).get(0).end.signal();
        disposer.reschedule();
        Thread.sleep(500);
        assertThat(getActive(disposer).size(), equalTo(MPS));
        assertThat(disposer.getBacklog().size(), equalTo(MPS));

        getActive(disposer).get(0).end.signal();
        disposer.reschedule();
        Thread.sleep(500);
        assertThat(getActive(disposer).size(), equalTo(MPS - 1));
        assertThat(disposer.getBacklog().size(), equalTo(MPS - 1));
    }

    @Test
    void preventLivelockWithManyStalledInstances() throws Throwable {
        AsyncResourceDisposer disposer = AsyncResourceDisposer.get();

        final int MPS = AsyncResourceDisposer.MAXIMUM_POOL_SIZE;

        // Fill with stalled
        for (int i = 0; i < MPS; i++) {
            disposer.dispose(new OccupyingDisposable());
        }

        for (int i = 0; i < 100; i++) {
            disposer.dispose(new SuccessfulDisposable());
        }

        // All slots occupied
        disposer.reschedule();
        Thread.sleep(1000);
        OccupyingDisposable.signal = true;
        Thread.sleep(1000);
        assertThat(disposer.getBacklog(), iterableWithSize(MPS));
    }

    @Test
    @Issue("https://github.com/jenkinsci/resource-disposer-plugin/issues/168")
    void rescheduleDoesNotQueueAnItemThatIsAlreadyQueued() throws Exception {
        AsyncResourceDisposer disposer = AsyncResourceDisposer.get();

        final int MPS = AsyncResourceDisposer.MAXIMUM_POOL_SIZE;

        // Occupy every worker thread
        List<BlockingDisposable> blocking = new ArrayList<>();
        for (int i = 0; i < MPS; i++) {
            BlockingDisposable bd = new BlockingDisposable();
            blocking.add(bd);
            disposer.dispose(bd);
        }
        for (BlockingDisposable bd : blocking) {
            bd.start.block();
        }

        try {
            // Waits in the executor queue, as nothing is free to run it
            disposer.dispose(new SuccessfulDisposable());
            assertThat(getWorkerQueueSize(disposer), equalTo(1));

            // The periodic rescheduling must not submit it again while it waits
            for (int i = 0; i < 5; i++) {
                disposer.reschedule();
            }
            assertThat(getWorkerQueueSize(disposer), equalTo(1));
        } finally {
            for (BlockingDisposable bd : blocking) {
                bd.end.signal();
            }
        }

        // Once a thread frees up, the queued item runs and is removed
        long deadline = System.currentTimeMillis() + 10_000;
        while (!disposer.getBacklog().isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertThat(disposer.getBacklog(), empty());
        assertThat(getWorkerQueueSize(disposer), equalTo(0));
    }

    private static int getWorkerQueueSize(AsyncResourceDisposer disposer) throws Exception {
        Field field = AsyncResourceDisposer.class.getDeclaredField("worker");
        field.setAccessible(true);
        return ((ThreadPoolExecutor) field.get(disposer)).getQueue().size();
    }

    private static void setInternalState(Object obj, String fieldName, Object newValue)
            throws NoSuchFieldException, IllegalAccessException {
        Field field = obj.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(obj, newValue);
    }

    private static ArrayList<BlockingDisposable> getActive(AsyncResourceDisposer disposer) {
        ArrayList<BlockingDisposable> bds = new ArrayList<>();
        for (AsyncResourceDisposer.WorkItem wa : disposer.getBacklog()) {
            BlockingDisposable disposable = (BlockingDisposable) wa.getDisposable();
            if (disposable.isActive()) {
                bds.add(disposable);
            }
        }
        return bds;
    }

    private static final class SameDisposable extends FailingDisposable {
        @Serial
        private static final long serialVersionUID = 6769179986158394005L;

        @Override
        public int hashCode() {
            return 73;
        }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof SameDisposable;
        }
    }

    private static final class ThrowDisposable implements Disposable {
        @Serial
        private static final long serialVersionUID = -6079270961651246596L;

        private final Throwable ex;

        ThrowDisposable(Throwable ex) {
            this.ex = ex;
        }

        @Override
        public @NonNull State dispose() throws Throwable {
            throw ex;
        }

        @Override
        public @NonNull String getDisplayName() {
            return "Throwing";
        }
    }

    private static final class BlockingDisposable implements Disposable {
        @Serial
        private static final long serialVersionUID = 4648005477636912909L;

        private final OneShotEvent start = new OneShotEvent();
        private final OneShotEvent end = new OneShotEvent();

        @NonNull
        @Override
        public State dispose() throws Throwable {
            start.signal();
            end.block();
            return State.PURGED;
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return "Blocked " + hashCode();
        }

        private boolean isActive() {
            return start.isSignaled() && !end.isSignaled();
        }
    }

    private static final class OccupyingDisposable implements Disposable {
        @Serial
        private static final long serialVersionUID = 4648005477636912909L;

        public static volatile boolean signal = false;

        @NonNull
        @Override
        public State dispose() throws Throwable {
            while (!signal) {
                Thread.sleep(10);
            }
            return State.TO_DISPOSE;
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return "Occupado";
        }
    }

    private static final class SuccessfulDisposable implements Disposable {
        @Serial
        private static final long serialVersionUID = 4648005477636912909L;

        @NonNull
        @Override
        public State dispose() {
            System.out.println("SD" + System.identityHashCode(this));
            return State.PURGED;
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return "Yes, Sir!";
        }
    }

    private static final class StatefulDisposable implements Disposable {

        @Serial
        private static final long serialVersionUID = 3830077773214369355L;

        private final List<Disposable.State> states;
        private final AtomicInteger invocationCount;

        StatefulDisposable(Disposable.State... states) {
            this.states = Collections.unmodifiableList(Arrays.asList(states));
            this.invocationCount = new AtomicInteger();
        }

        public int getInvocationCount() {
            return invocationCount.get();
        }

        @NonNull
        @Override
        public State dispose() {
            return states.get(invocationCount.getAndIncrement());
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return "Stateful Disposable";
        }
    }
}
