package io.labs64.paymentgateway.config;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.autoconfigure.task.TaskSchedulingProperties;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import static org.assertj.core.api.Assertions.assertThat;

class WorkerSchedulingConfigurationTest {

    @Test
    void schedulingIsEnabledForTheGatewayWebApplication() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TaskSchedulingAutoConfiguration.class))
                .withBean("dataSource", Object.class, Object::new)
                .withBean("entityManagerFactory", Object.class, Object::new)
                .withUserConfiguration(WorkerSchedulingConfiguration.class)
                .run(context -> {
                    assertThat(context).hasSingleBean(WorkerSchedulingConfiguration.class);
                    assertThat(context).hasSingleBean(ScheduledAnnotationBeanPostProcessor.class);
                });
    }

    @Test
    void schedulingIsDisabledForTheNonWebMigrationJob() {
        new ApplicationContextRunner()
                .withUserConfiguration(WorkerSchedulingConfiguration.class)
                .run(context -> {
                    assertThat(context).doesNotHaveBean(WorkerSchedulingConfiguration.class);
                    assertThat(context).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class);
                });
    }

    @Test
    void asyncTasksUseSeparateExecutorWhenSchedulerThreadsAreBusy() throws IOException {
        final CountDownLatch started = new CountDownLatch(2);
        final CountDownLatch release = new CountDownLatch(1);
        final List<PropertySource<?>> applicationProperties = new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yml"));

        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        TaskExecutionAutoConfiguration.class, TaskSchedulingAutoConfiguration.class))
                .withBean("dataSource", Object.class, Object::new)
                .withBean("entityManagerFactory", Object.class, Object::new)
                .withUserConfiguration(WorkerSchedulingConfiguration.class, AsyncTestConfiguration.class)
                .withPropertyValues("spring.task.scheduling.pool.size=2")
                .withInitializer(context -> applicationProperties.forEach(
                        context.getEnvironment().getPropertySources()::addLast))
                .run(context -> {
                    assertThat(context).hasBean("applicationTaskExecutor");
                    assertThat(context.getBean("applicationTaskExecutor")).isInstanceOf(ThreadPoolTaskExecutor.class);
                    final ThreadPoolTaskScheduler scheduler = context.getBean(ThreadPoolTaskScheduler.class);
                    assertThat(scheduler.getScheduledThreadPoolExecutor().getCorePoolSize()).isEqualTo(2);
                    try {
                        for (int i = 0; i < 2; i++) {
                            scheduler.execute(() -> {
                                started.countDown();
                                try {
                                    release.await();
                                } catch (InterruptedException exception) {
                                    Thread.currentThread().interrupt();
                                }
                            });
                        }
                        assertThat(started.await(4, TimeUnit.SECONDS)).isTrue();
                        final String threadName = context.getBean(AsyncProbe.class).threadName().get(4, TimeUnit.SECONDS);
                        assertThat(threadName).doesNotStartWith("payment-worker-");
                    } finally {
                        release.countDown();
                    }
                });
    }

    @Test
    void schedulingPoolSizeCanBeConfigured() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TaskSchedulingAutoConfiguration.class))
                .withBean("dataSource", Object.class, Object::new)
                .withBean("entityManagerFactory", Object.class, Object::new)
                .withUserConfiguration(WorkerSchedulingConfiguration.class)
                .withPropertyValues("spring.task.scheduling.pool.size=3",
                        "spring.task.scheduling.thread-name-prefix=payment-worker-",
                        "spring.task.scheduling.shutdown.await-termination=true",
                        "spring.task.scheduling.shutdown.await-termination-period=12s")
                .run(context -> {
                    assertThat(context).hasSingleBean(ThreadPoolTaskScheduler.class);
                    final ThreadPoolTaskScheduler scheduler = context.getBean(ThreadPoolTaskScheduler.class);
                    assertThat(scheduler.getScheduledThreadPoolExecutor().getCorePoolSize()).isEqualTo(3);
                    assertThat(scheduler.getThreadNamePrefix()).isEqualTo("payment-worker-");
                    final TaskSchedulingProperties properties = context.getBean(TaskSchedulingProperties.class);
                    assertThat(properties.getShutdown().isAwaitTermination()).isTrue();
                    assertThat(properties.getShutdown().getAwaitTerminationPeriod()).isEqualTo(java.time.Duration.ofSeconds(12));
                    assertThat(context.getSourceApplicationContext().getBeanFactory()
                            .getBeanDefinition("taskScheduler").getDependsOn())
                            .contains("dataSource", "entityManagerFactory");
                });
    }

    @Test
    void runningTaskFinishesBeforeItsDatabaseDependenciesAreDestroyed() {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch closing = new CountDownLatch(1);
        final AtomicBoolean dependenciesOpen = new AtomicBoolean();

        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TaskSchedulingAutoConfiguration.class))
                .withBean("dataSource", TrackedResource.class, TrackedResource::new,
                        definition -> definition.setDestroyMethodName("close"))
                .withBean("entityManagerFactory", TrackedResource.class, TrackedResource::new,
                        definition -> definition.setDestroyMethodName("close"))
                .withUserConfiguration(WorkerSchedulingConfiguration.class)
                .withPropertyValues("spring.task.scheduling.shutdown.await-termination=true",
                        "spring.task.scheduling.shutdown.await-termination-period=5s")
                .run(context -> {
                    final TrackedResource dataSource = context.getBean("dataSource", TrackedResource.class);
                    final TrackedResource entityManager = context.getBean("entityManagerFactory", TrackedResource.class);
                    context.getSourceApplicationContext().addApplicationListener(
                            (ApplicationListener<ContextClosedEvent>) event -> closing.countDown());
                    context.getBean(ThreadPoolTaskScheduler.class).execute(() -> {
                        started.countDown();
                        try {
                            if (release.await(4, TimeUnit.SECONDS)) {
                                dependenciesOpen.set(!dataSource.closed.get() && !entityManager.closed.get());
                            }
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                        }
                    });
                    assertThat(started.await(4, TimeUnit.SECONDS)).isTrue();
                    final Thread closeThread = new Thread(context.getSourceApplicationContext()::close);
                    closeThread.start();
                    try {
                        assertThat(closing.await(4, TimeUnit.SECONDS)).isTrue();
                    } finally {
                        release.countDown();
                        closeThread.join(6000);
                    }
                    assertThat(closeThread.isAlive()).isFalse();
                    assertThat(dependenciesOpen.get()).isTrue();
                    assertThat(dataSource.closed.get()).isTrue();
                    assertThat(entityManager.closed.get()).isTrue();
                });
    }

    static class TrackedResource implements AutoCloseable {
        final AtomicBoolean closed = new AtomicBoolean();

        @Override
        public void close() {
            closed.set(true);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAsync
    static class AsyncTestConfiguration {
        @Bean
        AsyncProbe asyncProbe() {
            return new AsyncProbe();
        }
    }

    static class AsyncProbe {
        @Async
        public CompletableFuture<String> threadName() {
            return CompletableFuture.completedFuture(Thread.currentThread().getName());
        }
    }
}
