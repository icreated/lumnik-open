package io.lumnik.hub.entity.resolution;

import java.sql.Connection;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/** A resolver a test stubs {@code resolve} of, for a pass over rows that are all there: it releases nothing (#2857). */
abstract class NothingGoneResolver extends CascadeResolver {

  @Override
  public int release(long tenantId, String entityType, UUID runId,
      Function<Connection, List<EntityIdentityRepository.Address>> gone) {
    return 0;
  }
}
