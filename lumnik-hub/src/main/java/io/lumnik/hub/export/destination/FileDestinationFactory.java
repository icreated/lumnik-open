package io.lumnik.hub.export.destination;

import java.util.Map;

public interface FileDestinationFactory {
    String kind();
    FileDestination build(Map<String, Object> cfg);

    /**
     * Where files land (#2242, spec §6): the destination's fields as this factory resolves them to build it, defaults
     * applied, one per line, without the secret references or the host key. Taken from the template configuration,
     * before the name tokens resolve: one address per Export, not one per file.
     */
    String address(Map<String, Object> cfg);

    /** The registry validates only {@code kind}; each factory checks its own required fields with
     *  this before touching the network, so a missing one fails as a named
     *  {@link FileDestinationException} rather than an NPE deep in a client. {@code label} is the
     *  transport's name in messages ({@code "S3"}, {@code "SFTP"}). A missing field is the
     *  configuration's: {@link FileDestinationException.Fault#REFUSED}. */
    static String required(Map<String, Object> cfg, String label, String field) {
        if (!(cfg.get(field) instanceof String value) || value.isBlank())
            throw new FileDestinationException(FileDestinationException.Fault.REFUSED,
                label + " destination: '" + field + "' is required", null);
        return value;
    }
}
