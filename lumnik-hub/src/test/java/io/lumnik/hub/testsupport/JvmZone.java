package io.lumnik.hub.testsupport;

import io.lumnik.hub.testsupport.EventItSupport.RunnableEx;

import java.util.TimeZone;

/** The JVM's default zone, set for one check and restored: pgJDBC builds and binds a java.sql time in it. */
public final class JvmZone {

    private JvmZone() {}

    public static void inZone(String zone, RunnableEx check) throws Exception {
        TimeZone saved = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(zone));
            check.run();
        } finally {
            TimeZone.setDefault(saved);
        }
    }
}
