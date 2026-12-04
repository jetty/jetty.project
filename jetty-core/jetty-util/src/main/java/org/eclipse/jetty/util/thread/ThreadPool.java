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

import java.io.Closeable;
import java.util.concurrent.Executor;

import org.eclipse.jetty.util.ExceptionUtil;
import org.eclipse.jetty.util.VirtualThreads;
import org.eclipse.jetty.util.annotation.ManagedAttribute;
import org.eclipse.jetty.util.annotation.ManagedObject;
import org.eclipse.jetty.util.component.LifeCycle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * <p>A pool for threads.</p>
 * <p>A specialization of Executor interface that provides reporting methods (eg {@link #getThreads()})
 * and the option of configuration methods (e.g. @link {@link SizedThreadPool#setMaxThreads(int)}).</p>
 */
@ManagedObject("Pool of Threads")
public interface ThreadPool extends Executor
{
    /**
     * Blocks until the thread pool is {@link LifeCycle#stop stopped}.
     *
     * @throws InterruptedException if thread was interrupted
     */
    void join() throws InterruptedException;

    /**
     * @return The total number of threads currently in the pool
     */
    @ManagedAttribute("number of threads in pool")
    int getThreads();

    /**
     * @return The number of idle threads in the pool
     */
    @ManagedAttribute("number of idle threads in pool")
    int getIdleThreads();

    /**
     * @return True if the pool is low on threads
     */
    @ManagedAttribute("indicates the pool is low on available threads")
    boolean isLowOnThreads();

    /**
     * <p>Specialized sub-interface of ThreadPool that allows to get/set
     * the minimum and maximum number of threads of the pool.</p>
     */
    interface SizedThreadPool extends ThreadPool
    {
        /**
         * @return the minimum number of threads
         */
        int getMinThreads();

        /**
         * @return the maximum number of threads
         */
        int getMaxThreads();

        /**
         * @param threads the minimum number of threads
         */
        void setMinThreads(int threads);

        /**
         * @param threads the maximum number of threads
         */
        void setMaxThreads(int threads);

        /**
         * @return a ThreadPoolBudget for this sized thread pool,
         * or null of no ThreadPoolBudget can be returned
         */
        default ThreadPoolBudget getThreadPoolBudget()
        {
            return null;
        }
    }

    /**
     * <p>Execute a task immediately without queueing.   This may use a
     * {@code ReservedThread}, a {@code Virtual Thread}, a call to {@link Invocable#invokeNonBlocking(Runnable)},
     * a newly spawned thread, or direct execution.
     *
     * @param executor An executor that may be used
     * @param task The task that must be executed.
     */
    static void executeImmediately(Executor executor, Runnable task)
    {
        if (task == null)
            return;

        Invocable.InvocationType invocationType = Invocable.getInvocationType(task);
        if (invocationType == Invocable.InvocationType.NON_BLOCKING)
        {
            task.run();
            return;
        }
        if (invocationType == Invocable.InvocationType.EITHER)
        {
            Invocable.invokeNonBlocking(task);
            return;
        }

        if (executor instanceof TryExecutor tryExecutor && tryExecutor.tryExecute(task))
            return;

        // The task cannot be queued, so it must run on an unlimited virtual threads
        // executor: VirtualThreadPool has one, while the virtual threads executor
        // of other executors may be limited, so use the default one instead.
        Executor vtExecutor = executor instanceof VirtualThreadPool ? executor : VirtualThreads.getVirtualThreadsExecutor(executor);
        if (vtExecutor instanceof VirtualThreadPool vtp)
            vtExecutor = vtp.getVirtualThreadsExecutor();
        else if (vtExecutor != null)
            vtExecutor = VirtualThreads.getDefaultVirtualThreadsExecutor();
        if (vtExecutor != null)
        {
            vtExecutor.execute(task);
            return;
        }

        try
        {
            new Thread(task, "jetty-immediate-executor").start();
        }
        catch (Throwable ignored)
        {
            task.run();
        }
    }

    /**
     * Rejects a job that cannot be executed.
     * @param task The job to be rejected
     * @param cause The reason for the rejection
     * @return True if the job was closed, false if it was not a {@link Closeable} job.
     */
    static boolean reject(Runnable task, Throwable cause)
    {
        Logger log = LoggerFactory.getLogger(ThreadPool.class);
        if (log.isDebugEnabled())
            log.debug("rejected {}", task, cause);
        if (task instanceof Closeable closeable)
        {
            try
            {
                closeable.close();
            }
            catch (Throwable t)
            {
                log.warn("Unable to close rejected job: {}", task, t);
                ExceptionUtil.addSuppressedIfNotAssociated(cause, t);
            }
            return true;
        }
        return false;
    }
}
