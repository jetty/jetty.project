//
// ========================================================================
// Copyright (c) 1995 Mort Bay Consulting Pty Ltd and others.
//
// This program and the accompanying materials are made available under the
// terms of the Eclipse Public License v. 2.0 which is available at
// https://www.eclipse.org/legal/epl-2.0, or the Apache License, Version 2.0
// which is available at https://www.apache.org/licenses/LICENSE-2.0.
//
// SPDX-License-Identifier: EPL-2.0 OR Apache-2.0
// ========================================================================
//

package org.eclipse.jetty.util.thread;

import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.jetty.util.StringUtil;
import org.eclipse.jetty.util.VirtualThreads;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledForJreRange;
import org.junit.jupiter.api.condition.JRE;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisabledForJreRange(max = JRE.JAVA_20)
public class VirtualThreadPoolTest
{
    @Test
    public void testNamed() throws Exception
    {
        VirtualThreadPool vtp = new VirtualThreadPool();
        vtp.setName("namedV");
        vtp.start();

        CompletableFuture<String> name = new CompletableFuture<>();
        vtp.execute(() -> name.complete(Thread.currentThread().getName()));

        assertThat(name.get(5, TimeUnit.SECONDS), startsWith("namedV"));

        vtp.stop();
    }

    @Test
    public void testJoin() throws Exception
    {
        VirtualThreadPool vtp = new VirtualThreadPool();
        vtp.start();

        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch joined = new CountDownLatch(1);

        vtp.execute(() ->
        {
            try
            {
                running.countDown();
                vtp.join();
                joined.countDown();
            }
            catch (Throwable t)
            {
                throw new RuntimeException(t);
            }
        });

        assertTrue(running.await(5, TimeUnit.SECONDS));
        assertThat(joined.getCount(), is(1L));
        vtp.stop();
        assertTrue(joined.await(5, TimeUnit.SECONDS));
    }

    @Test
    public void testExecute() throws Exception
    {
        VirtualThreadPool vtp = new VirtualThreadPool();
        vtp.start();

        CountDownLatch ran = new CountDownLatch(1);
        vtp.execute(ran::countDown);
        assertTrue(ran.await(5, TimeUnit.SECONDS));
        vtp.stop();
    }

    @Test
    public void testTry() throws Exception
    {
        VirtualThreadPool vtp = new VirtualThreadPool();
        vtp.start();

        CountDownLatch ran = new CountDownLatch(1);
        assertTrue(vtp.tryExecute(ran::countDown));
        assertTrue(ran.await(5, TimeUnit.SECONDS));
        vtp.stop();
    }

    @Test
    public void testTrackingDump() throws Exception
    {
        VirtualThreadPool vtp = new VirtualThreadPool();
        vtp.setTracking(true);
        vtp.start();

        assertThat(vtp.getVirtualThreadsExecutor(), instanceOf(TrackingExecutor.class));
        TrackingExecutor trackingExecutor = (TrackingExecutor)vtp.getVirtualThreadsExecutor();
        assertThat(trackingExecutor.size(), is(0));

        CountDownLatch waitersStarted = new CountDownLatch(2);
        CountDownLatch spinnersStarted = new CountDownLatch(2);
        CountDownLatch spinnerSpinning = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Waiter waiter1 = new Waiter(waitersStarted, release);
        Waiter waiter2 = new Waiter(waitersStarted, release);
        Spinner spinner = new Spinner(spinnersStarted, spinnerSpinning, release);
        try
        {
            vtp.execute(waiter1);
            vtp.execute(waiter2);
            assertTrue(waitersStarted.await(5, TimeUnit.SECONDS));
            await().atMost(5, TimeUnit.SECONDS).until(
                () -> waiter1.getThread().getState() == Thread.State.TIMED_WAITING &&
                    waiter2.getThread().getState() == Thread.State.TIMED_WAITING);

            vtp.execute(spinner);
            vtp.execute(spinner);
            assertTrue(spinnersStarted.await(5, TimeUnit.SECONDS));
            assertTrue(spinnerSpinning.await(5, TimeUnit.SECONDS));
            assertThat(trackingExecutor.size(), is(4));

            vtp.setDetailedDump(false);
            String dump = vtp.dump();
            assertThat(count(dump, "VirtualThread[#"), is(4));
            assertThat(count(dump, "/runnable"), is(2));
            assertThat(count(dump, "/runnable@"), greaterThanOrEqualTo(1));
            assertThat(count(dump, "waiting"), is(2));
            assertThat(count(dump, "VirtualThreadPoolTest.java"), is(0));

            vtp.setDetailedDump(true);
            dump = vtp.dump();
            assertThat(count(dump, "VirtualThread[#"), is(4));
            assertThat(count(dump, "/runnable"), is(2));
            assertThat(count(dump, "/runnable@"), greaterThanOrEqualTo(1));
            assertThat(count(dump, "waiting"), is(2));
            assertThat(count(dump, "VirtualThreadPoolTest.java"), is(4));
            assertThat(count(dump, "CountDownLatch.await("), is(2));
        }
        finally
        {
            release.countDown();
            vtp.stop();
        }
    }

    @Test
    public void testMaxConcurrentTasks() throws Exception
    {
        VirtualThreadPool vtp = new VirtualThreadPool();
        vtp.setMaxConcurrentTasks(1);
        vtp.start();

        AtomicBoolean run1 = new AtomicBoolean();
        CountDownLatch latch1 = new CountDownLatch(1);
        vtp.execute(() ->
        {
            try
            {
                // Simulate a blocking call.
                run1.set(true);
                latch1.await();
            }
            catch (InterruptedException x)
            {
                throw new RuntimeException(x);
            }
        });

        // Wait for the first task to acquire the only permit.
        await().atMost(1, TimeUnit.SECONDS).until(run1::get);

        // Try to submit another task, it should not
        // be executed, and the caller must not block.
        CountDownLatch latch2 = new CountDownLatch(1);
        vtp.execute(latch2::countDown);
        assertFalse(latch2.await(1, TimeUnit.SECONDS));

        // Unblocking the first task allows the execution of the second task.
        latch1.countDown();

        assertTrue(latch2.await(5, TimeUnit.SECONDS));

        vtp.stop();
    }

    @Test
    public void testExecuteReleasesPermits() throws Exception
    {
        int maxTasks = 2;
        VirtualThreadPool vtp = new VirtualThreadPool(maxTasks);
        vtp.start();
        Semaphore semaphore = vtp.getBean(Semaphore.class);

        // Run more tasks than permits, the permits must be returned.
        int tasks = 10 * maxTasks;
        CountDownLatch ran = new CountDownLatch(tasks);
        for (int i = 0; i < tasks; ++i)
        {
            vtp.execute(ran::countDown);
        }
        assertTrue(ran.await(5, TimeUnit.SECONDS));
        await().atMost(5, TimeUnit.SECONDS).until(semaphore::availablePermits, is(maxTasks));

        vtp.stop();
    }

    @Test
    public void testTryExecuteReleasesPermits() throws Exception
    {
        int maxTasks = 2;
        VirtualThreadPool vtp = new VirtualThreadPool(maxTasks);
        vtp.start();
        Semaphore semaphore = vtp.getBean(Semaphore.class);

        for (int i = 0; i < 10 * maxTasks; ++i)
        {
            CountDownLatch ran = new CountDownLatch(1);
            await().atMost(5, TimeUnit.SECONDS).until(() -> vtp.tryExecute(ran::countDown));
            assertTrue(ran.await(5, TimeUnit.SECONDS));
        }
        await().atMost(5, TimeUnit.SECONDS).until(semaphore::availablePermits, is(maxTasks));

        vtp.stop();
    }

    @Test
    public void testTryExecuteWithoutPermits() throws Exception
    {
        VirtualThreadPool vtp = new VirtualThreadPool(1);
        vtp.start();

        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch unblock = new CountDownLatch(1);
        vtp.execute(() -> block(blocked, unblock));
        assertTrue(blocked.await(5, TimeUnit.SECONDS));

        // No permits available, tryExecute() must not accept the task.
        CountDownLatch ran = new CountDownLatch(1);
        assertFalse(vtp.tryExecute(ran::countDown));
        assertFalse(ran.await(500, TimeUnit.MILLISECONDS));

        // Once the permit is released, tryExecute() accepts the task.
        unblock.countDown();
        await().atMost(5, TimeUnit.SECONDS).until(() -> vtp.tryExecute(ran::countDown));
        assertTrue(ran.await(5, TimeUnit.SECONDS));

        vtp.stop();
    }

    @Test
    public void testTryExecuteReleasesPermitWhenExecutorThrows() throws Exception
    {
        Executor virtual = VirtualThreads.getDefaultVirtualThreadsExecutor();
        AtomicReference<RuntimeException> failure = new AtomicReference<>();
        VirtualThreadPool vtp = new VirtualThreadPool(1);
        vtp.setVirtualThreadsExecutor(task ->
        {
            RuntimeException x = failure.getAndSet(null);
            if (x != null)
                throw x;
            virtual.execute(task);
        });
        vtp.start();
        Semaphore semaphore = vtp.getBean(Semaphore.class);

        // A rejection makes tryExecute() return false.
        failure.set(new RejectedExecutionException());
        CountDownLatch ran = new CountDownLatch(1);
        assertFalse(vtp.tryExecute(ran::countDown));
        assertThat(semaphore.availablePermits(), is(1));

        // Other exceptions are rethrown.
        failure.set(new IllegalStateException());
        assertThrows(IllegalStateException.class, () -> vtp.tryExecute(ran::countDown));
        assertThat(semaphore.availablePermits(), is(1));

        // The permits have not leaked, so the task can be executed.
        assertTrue(vtp.tryExecute(ran::countDown));
        assertTrue(ran.await(5, TimeUnit.SECONDS));
        await().atMost(5, TimeUnit.SECONDS).until(semaphore::availablePermits, is(1));

        vtp.stop();
    }

    @Test
    public void testTryExecuteUnlimited() throws Exception
    {
        VirtualThreadPool vtp = new VirtualThreadPool(0);
        vtp.start();

        CountDownLatch ran = new CountDownLatch(1);
        assertTrue(vtp.tryExecute(ran::countDown));
        assertTrue(ran.await(5, TimeUnit.SECONDS));

        vtp.stop();
    }

    @Test
    public void testTryExecuteNotRunning()
    {
        VirtualThreadPool vtp = new VirtualThreadPool();
        assertFalse(vtp.tryExecute(() -> {}));
    }

    @Test
    public void testInterruptedWhileWaitingForPermitDoesNotAddPermit() throws Exception
    {
        Executor virtual = VirtualThreads.getDefaultVirtualThreadsExecutor();
        Queue<Thread> threads = new ConcurrentLinkedQueue<>();
        VirtualThreadPool vtp = new VirtualThreadPool(1);
        vtp.setVirtualThreadsExecutor(task -> virtual.execute(() ->
        {
            threads.add(Thread.currentThread());
            task.run();
        }));
        vtp.start();
        Semaphore semaphore = vtp.getBean(Semaphore.class);

        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch unblock = new CountDownLatch(1);
        vtp.execute(() -> block(blocked, unblock));
        assertTrue(blocked.await(5, TimeUnit.SECONDS));

        // This task waits for a permit.
        CountDownLatch ran = new CountDownLatch(1);
        vtp.execute(ran::countDown);
        await().atMost(5, TimeUnit.SECONDS).until(semaphore::hasQueuedThreads);
        // The blocked task is TIMED_WAITING, the task waiting for a permit is WAITING.
        Thread waiter = threads.stream()
            .filter(thread -> thread.getState() == Thread.State.WAITING)
            .findFirst()
            .orElseThrow();

        // Interrupt the task waiting for a permit, it must not run.
        waiter.interrupt();
        waiter.join(5000);
        assertFalse(waiter.isAlive());
        assertFalse(ran.await(500, TimeUnit.MILLISECONDS));

        // Releasing the blocked task must restore exactly the max number of permits.
        unblock.countDown();
        await().atMost(5, TimeUnit.SECONDS).until(semaphore::availablePermits, is(1));
        // Give time to a wrong extra release to happen.
        Thread.sleep(500);
        assertThat(semaphore.availablePermits(), is(1));

        vtp.stop();
    }

    @Test
    public void testExecuteImmediatelyWithVirtualThreadPoolWithoutPermits() throws Exception
    {
        VirtualThreadPool vtp = new VirtualThreadPool(1);
        vtp.start();

        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch unblock = new CountDownLatch(1);
        vtp.execute(() -> block(blocked, unblock));
        assertTrue(blocked.await(5, TimeUnit.SECONDS));

        // The task must run even if there are no permits, for example
        // because it may unblock the task that holds the only permit.
        CompletableFuture<Boolean> ran = new CompletableFuture<>();
        ThreadPool.executeImmediately(vtp, () ->
        {
            ran.complete(VirtualThreads.isVirtualThread());
            unblock.countDown();
        });
        assertTrue(ran.get(5, TimeUnit.SECONDS));

        vtp.stop();
    }

    @Test
    public void testExecuteImmediatelyWithQueuedThreadPoolAndVirtualThreadPoolWithoutPermits() throws Exception
    {
        VirtualThreadPool vtp = new VirtualThreadPool(1);
        QueuedThreadPool qtp = new QueuedThreadPool();
        qtp.setVirtualThreadsExecutor(vtp);
        qtp.addBean(vtp);
        qtp.start();

        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch unblock = new CountDownLatch(1);
        vtp.execute(() -> block(blocked, unblock));
        assertTrue(blocked.await(5, TimeUnit.SECONDS));

        // The task must run even if there are no permits, for example
        // because it may unblock the task that holds the only permit.
        CompletableFuture<Boolean> ran = new CompletableFuture<>();
        ThreadPool.executeImmediately(qtp, () ->
        {
            ran.complete(VirtualThreads.isVirtualThread());
            unblock.countDown();
        });
        assertTrue(ran.get(5, TimeUnit.SECONDS));

        qtp.stop();
    }

    @Test
    public void testExecuteImmediatelyWithQueuedThreadPoolAndVirtualThreadsExecutor() throws Exception
    {
        QueuedThreadPool qtp = new QueuedThreadPool();
        qtp.setReservedThreads(0);
        qtp.setVirtualThreadsExecutor(VirtualThreads.getDefaultVirtualThreadsExecutor());
        qtp.start();

        CompletableFuture<Boolean> ran = new CompletableFuture<>();
        ThreadPool.executeImmediately(qtp, () -> ran.complete(VirtualThreads.isVirtualThread()));
        assertTrue(ran.get(5, TimeUnit.SECONDS));

        qtp.stop();
    }

    @Test
    public void testExecuteImmediatelyWithQueuedThreadPoolAndFullVirtualThreadsExecutor() throws Exception
    {
        QueuedThreadPool qtp = new QueuedThreadPool();
        qtp.setReservedThreads(0);
        // A virtual threads executor that is full, and queues the tasks
        // until it can run them, which in this test never happens.
        Queue<Runnable> queued = new ConcurrentLinkedQueue<>();
        qtp.setVirtualThreadsExecutor(queued::add);
        qtp.start();

        // The task must run even if the virtual threads executor is full.
        CompletableFuture<Boolean> ran = new CompletableFuture<>();
        ThreadPool.executeImmediately(qtp, () -> ran.complete(VirtualThreads.isVirtualThread()));
        assertTrue(ran.get(5, TimeUnit.SECONDS));
        assertTrue(queued.isEmpty());

        qtp.stop();
    }

    @Test
    public void testVirtualThreadsExecuteHonorsMaxConcurrentTasks() throws Exception
    {
        VirtualThreadPool vtp = new VirtualThreadPool(1);
        vtp.start();

        // Must not bypass the limits of VirtualThreadPool.
        assertThat(VirtualThreads.getExecutor(vtp), sameInstance(vtp));

        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch unblock = new CountDownLatch(1);
        VirtualThreads.execute(vtp, () -> block(blocked, unblock));
        assertTrue(blocked.await(5, TimeUnit.SECONDS));

        // No permits available, the task must wait.
        CountDownLatch ran = new CountDownLatch(1);
        VirtualThreads.execute(vtp, ran::countDown);
        assertFalse(ran.await(500, TimeUnit.MILLISECONDS));

        // Releasing the permit allows the task to run.
        unblock.countDown();
        assertTrue(ran.await(5, TimeUnit.SECONDS));

        vtp.stop();
    }

    private static void block(CountDownLatch blocked, CountDownLatch unblock)
    {
        try
        {
            blocked.countDown();
            if (!unblock.await(30, TimeUnit.SECONDS))
                throw new IllegalStateException("timed out waiting for unblock");
        }
        catch (InterruptedException x)
        {
            throw new RuntimeException(x);
        }
    }

    public static int count(String str, String subStr)
    {
        if (StringUtil.isEmpty(str))
            return 0;

        int count = 0;
        int idx = 0;

        while ((idx = str.indexOf(subStr, idx)) != -1)
        {
            count++;
            idx += subStr.length();
        }

        return count;
    }

    private static class Waiter implements Runnable
    {
        private final CountDownLatch _started;
        private final CountDownLatch _release;
        private volatile Thread _thread;

        public Waiter(CountDownLatch started, CountDownLatch release)
        {
            _started = started;
            _release = release;
        }

        public Thread getThread()
        {
            return _thread;
        }

        @Override
        public void run()
        {
            try
            {
                _thread = Thread.currentThread();
                _started.countDown();
                if (!_release.await(30, TimeUnit.SECONDS))
                    throw new IllegalStateException("timed out waiting for release");
            }
            catch (InterruptedException e)
            {
                throw new RuntimeException(e);
            }
        }
    }

    private static class Spinner implements Runnable
    {
        private final CountDownLatch _started;
        private final CountDownLatch _spinning;
        private final CountDownLatch _release;

        public Spinner(CountDownLatch started, CountDownLatch spinning, CountDownLatch release)
        {
            _started = started;
            _spinning = spinning;
            _release = release;
        }

        @Override
        public void run()
        {
            _started.countDown();
            // Yield until both spinners have started, even with a single carrier.
            while (_started.getCount() > 0 && _release.getCount() > 0)
                Thread.yield();
            _spinning.countDown();
            while (_release.getCount() > 0)
                Thread.onSpinWait();
        }
    }
}
