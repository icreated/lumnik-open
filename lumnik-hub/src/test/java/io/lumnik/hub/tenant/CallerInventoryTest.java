package io.lumnik.hub.tenant;

import io.lumnik.hub.api.DeploymentWideInterceptor;
import io.lumnik.hub.hook.ActionHookInterceptor;
import io.lumnik.hub.security.PermissionInterceptor;
import io.lumnik.testkit.sources.SourceTree;
import jakarta.annotation.Priority;
import jakarta.interceptor.Interceptor;
import jakarta.ws.rs.Priorities;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A request's caller is computed once and bound around each phase that reads it, never left on the request's thread
 * (#2572). Rules that hold that, in every module of the reactor: every door is {@code @CallerBound}, every request
 * filter that runs after the caller is claimed runs as it ({@code Caller.runFor}), the binding comes before every
 * interceptor that reads the caller, no main code keeps a {@code ThreadLocal}, and a {@code ScopedValue} lives only in
 * the classes that bind a context.
 */
class CallerInventoryTest {

  /** {@code @Path(}, {@code @Path (} or {@code @jakarta.ws.rs.Path(}, as {@code DoorInventoryTest} reads a door. */
  private static final Pattern PATH_ANNOTATION = Pattern.compile("@(?:jakarta\\.ws\\.rs\\.)?Path\\s*\\(");

  private static final Pattern CALLER_BOUND = Pattern.compile("@(?:io\\.lumnik\\.common\\.tenant\\.)?CallerBound\\b");

  private static final Pattern REQUEST_FILTER =
      Pattern.compile("implements\\b[^{]*\\bContainerRequestFilter\\b|@ServerRequestFilter\\b");

  private static final Pattern THREAD_LOCAL = Pattern.compile("\\b(?:Inheritable)?ThreadLocal\\b");

  private static final Pattern SCOPED_VALUE = Pattern.compile("\\bScopedValue\\b");

  /**
   * A context key handed to {@code where(…)}, however it is spelled: qualified, statically imported, or chained on a
   * carrier. The {@code ScopedValue} rule alone misses {@code import static java.lang.ScopedValue.where}, an import
   * the scan does not read.
   */
  private static final Pattern KEY_BOUND =
      Pattern.compile("\\bwhere\\s*\\(\\s*(?:[\\w.]+\\.)?(?:TENANT|USER|ROLES|VIA|SYSTEM_MODE|SCOPES)\\b");

  /** The classes that bind a context, each with what it binds: a {@code ScopedValue} anywhere else is a new one. */
  private static final Map<String, String> BINDERS = Map.of(
      "io.lumnik.hub.connector.rest.AnswerMemory", "what a run holds of the hub's memory: read by the REST client beneath it (#2740)",
      "io.lumnik.common.tenant.CurrentTenantHolder", "the tenant's key and its reader",
      "io.lumnik.common.security.CurrentRolesHolder", "the roles' key and its reader",
      "io.lumnik.common.tenant.Caller", "the user's, the roles' and the via's keys; binds a request's caller",
      "io.lumnik.common.tenant.TenantContext", "system mode's key; binds it, and the tenant alone (callAs)",
      "io.lumnik.hub.scheduler.TenantScope", "binds the tenant for per-tenant work, with its log context",
      "io.lumnik.hub.secret.SecretAudience", "the secret readers' scopes' key; binds them");

  /** A string literal, so a {@code "@Path("} written as text makes no door. */
  private static final Pattern STRING_LITERAL = Pattern.compile("\"(?:\\\\.|[^\"\\\\\n])*\"");

  @Test
  void every_door_runs_as_its_caller() throws IOException {
    Map<String, String> doors = sources(PATH_ANNOTATION);
    assertThat(doors).as("an empty sweep is not a clean one").hasSizeGreaterThan(50);

    List<String> unbound = doors.entrySet().stream()
        .filter(door -> !CALLER_BOUND.matcher(door.getValue()).find()).map(Map.Entry::getKey).toList();
    assertThat(unbound).as("""
        These doors' methods would run as nobody: the caller is bound around a door's method, never left on the \
        request's thread. Mark the class @CallerBound.""").isEmpty();
  }

  @Test
  void every_filter_after_the_claim_runs_as_the_caller() throws Exception {
    int claim = priority(TenantContextFilter.class);
    Map<String, String> filters = sources(REQUEST_FILTER);
    assertThat(filters).as("the sweep finds the claiming filter itself").containsKey(TenantContextFilter.class.getName());

    List<String> unbound = new ArrayList<>();
    for (var f : filters.entrySet()) {
      if (f.getKey().equals(TenantContextFilter.class.getName())) continue;   // claims it
      Class<?> type;
      try {
        type = Class.forName(f.getKey());
      } catch (ClassNotFoundException notInThisBuild) {
        continue;   // a file this build does not compile (the pro sources under -DopenEdition): it filters nothing
      }
      // At the claim's own priority, the order against TenantContextFilter is undefined: held like one after it.
      if (priority(type) < claim) continue;   // runs before the caller exists
      if (!f.getValue().contains("Caller.runFor(")) unbound.add(f.getKey());
    }
    assertThat(unbound).as("""
        These request filters run after the caller is claimed but not as it: whatever they read of the tenant, the \
        user or the roles, even through a helper, reads nothing. Run the body through Caller.runFor(ctx, …).""")
        .isEmpty();
  }

  @Test
  void the_caller_is_bound_before_any_interceptor_reads_it() {
    int binding = priority(CallerBinding.class);
    assertThat(binding).as("the deployment-wide check reads the roles and the tenant")
        .isLessThan(priority(DeploymentWideInterceptor.class));
    assertThat(binding).as("@Transactional: a connection taken inside it binds RLS to the caller's tenant")
        .isLessThan(Interceptor.Priority.PLATFORM_BEFORE + 200);
    assertThat(binding).as("the action hooks read the tenant").isLessThan(priority(ActionHookInterceptor.class));
    assertThat(binding).as("the role gate reads the roles").isLessThan(priority(PermissionInterceptor.class));
  }

  /** A ThreadLocal is set in one place and cleared in another, or never: the context is a ScopedValue now. */
  @Test
  void no_main_code_keeps_a_thread_local() throws IOException {
    assertThat(sources(THREAD_LOCAL).keySet()).as("""
        A ThreadLocal outlives the call that set it, on a pooled thread, unless someone remembers to clear it. \
        Bind a ScopedValue for the span of the work instead (#2572).""").isEmpty();
  }

  @Test
  void a_context_is_bound_only_by_its_helpers() throws IOException {
    Map<String, String> holders = sources(SCOPED_VALUE);
    assertThat(holders.keySet()).as("""
        A ScopedValue outside the binding helpers: a context bound from somewhere new. Bind it through Caller, \
        TenantContext, TenantScope or SecretAudience, or list the class in BINDERS with what it binds.""")
        .isSubsetOf(BINDERS.keySet());
    assertThat(BINDERS.keySet()).as("a listed binder that binds nothing any more is a stale entry")
        .isSubsetOf(holders.keySet());
    assertThat(sources(KEY_BOUND).keySet()).as("a context key bound outside the binding helpers")
        .isSubsetOf(BINDERS.keySet());
  }

  @Test
  void a_door_or_a_filter_is_read_from_code_not_from_text() {
    assertThat(PATH_ANNOTATION.matcher(code("class R { int at = s.indexOf(\"@Path(\\\"\"); }")).find()).isFalse();
    assertThat(CALLER_BOUND.matcher(code("@CallerBound\n@Path(\"/x\") class R {}")).find()).isTrue();
    assertThat(CALLER_BOUND.matcher(code("/* @CallerBound */ @Path(\"/x\") class R {}")).find()).isFalse();
    assertThat(REQUEST_FILTER.matcher("public class F implements ContainerRequestFilter, ContainerResponseFilter {")
        .find()).isTrue();
    assertThat(KEY_BOUND.matcher(code("class C { void f() { where(CurrentTenantHolder.TENANT, 3L).run(w); } }")).find())
        .as("a statically imported where").isTrue();
    assertThat(KEY_BOUND.matcher(code("class C { void f() { c.where(TENANT, 3L); } }")).find()).isTrue();
    assertThat(KEY_BOUND.matcher(code("class C { String s = \"where(TENANT\"; }")).find()).as("in a string").isFalse();
  }

  /** A JAX-RS provider without {@code @Priority} runs at {@code USER}, as the spec says. */
  private static int priority(Class<?> type) {
    Priority p = type.getAnnotation(Priority.class);
    return p == null ? Priorities.USER : p.value();
  }

  private static String code(String src) {
    return STRING_LITERAL.matcher(SourceTree.code(src)).replaceAll("\"\"");
  }

  /** Every main class of the reactor whose code matches {@code marker}: its name, and its code. */
  private static Map<String, String> sources(Pattern marker) throws IOException {
    Map<String, String> found = new TreeMap<>();
    for (Path root : SourceTree.reactorMainRoots()) {
      try (Stream<Path> files = Files.walk(root)) {
        for (Path f : files.filter(f -> f.toString().endsWith(".java")).toList()) {
          String code = code(Files.readString(f));
          if (marker.matcher(code).find()) found.put(className(root, f), code);
        }
      }
    }
    return found;
  }

  private static String className(Path sourceRoot, Path file) {
    String rel = sourceRoot.relativize(file).toString();
    return rel.substring(0, rel.length() - ".java".length()).replace(File.separatorChar, '.');
  }
}
