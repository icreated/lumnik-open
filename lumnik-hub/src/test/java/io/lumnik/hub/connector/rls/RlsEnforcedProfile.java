package io.lumnik.hub.connector.rls;

import io.quarkus.test.junit.QuarkusTestProfile;

import java.util.List;
import java.util.Map;

/** Boots the platform against the RLS-enforced Postgres (non-owner lumnik_app default DS). */
public class RlsEnforcedProfile implements QuarkusTestProfile {
  @Override
  public List<TestResourceEntry> testResources() {
    return List.of(new TestResourceEntry(RlsEnforcedPgResource.class));
  }

  /**
   * {@code lumnik.ask.require-hardened-readonly} is back on here (#1987): {@code %test} turns it off because its
   * readonly role is the DevServices owner, while this harness connects as the real {@code lumnik_readonly}, with
   * {@code 02-extensions.sql} applied by {@code RlsEnforcedPgResource} — so every Ask under this profile goes through
   * the check production runs.
   */
  @Override
  public Map<String, String> getConfigOverrides() {
    return Map.of("lumnik.ask.require-hardened-readonly", "true");
  }
}
