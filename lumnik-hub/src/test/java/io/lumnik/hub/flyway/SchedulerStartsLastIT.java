package io.lumnik.hub.flyway;

import io.lumnik.hub.connector.runtime.ConnectorEngine;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduler;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.enterprise.inject.spi.ObserverMethod;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2950: a first tick ran while a later startup step had still to give the connector engine its places. The order of
 * the steps is read from the running application, so a step added later is held to it too.
 */
@QuarkusTest
class SchedulerStartsLastIT {

    @Inject BeanManager beans;
    @Inject Scheduler scheduler;

    @Test
    void every_startup_step_of_the_hub_runs_before_the_scheduler_starts() {
        List<ObserverMethod<? super StartupEvent>> steps = beans.resolveObserverMethods(new StartupEvent()).stream()
            .filter(step -> step.getBeanClass().getName().startsWith("io.lumnik.")).toList();
        int start = steps.stream().filter(step -> step.getBeanClass() == PlatformFlywayRunner.class)
            .mapToInt(ObserverMethod::getPriority).max().orElseThrow();

        assertThat(steps).filteredOn(step -> step.getBeanClass() != PlatformFlywayRunner.class && step.getPriority() >= start)
            .extracting(step -> step.getBeanClass().getSimpleName() + " " + step.getPriority())
            .as("steps the scheduler (%d) does not wait for", start).isEmpty();
        assertThat(steps).as("the step #2950 is about").extracting(ObserverMethod::getBeanClass).contains(ConnectorEngine.class);
        assertThat(scheduler.isRunning()).as("the scheduler, once the hub is up").isTrue();
    }
}
