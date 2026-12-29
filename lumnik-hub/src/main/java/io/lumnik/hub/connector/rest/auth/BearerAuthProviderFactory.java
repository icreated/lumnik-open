package io.lumnik.hub.connector.rest.auth;

import io.lumnik.common.text.Text;
import io.lumnik.hub.connector.secret.SecretRefs;
import io.lumnik.hub.connector.rest.RestRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

@ApplicationScoped
public class BearerAuthProviderFactory implements AuthProviderFactory {

    private final SecretRefs secrets;

    @Inject
    public BearerAuthProviderFactory(SecretRefs secrets) { this.secrets = secrets; }

    @Override public String kind() { return "bearer"; }

    @Override public AuthProvider build(AuthSpec spec) {
        String envName = spec.config().get("token_env");
        String inline  = spec.config().get("token_value");
        // An inline `token_value` is the fallback for a MISSING reference, not for an unresolved
        // one: naming a secret that nothing holds is a misconfiguration, and silently using the
        // literal beside it would hide exactly that.
        String token = envName == null ? inline : secrets.lookup(envName);
        // The word before the token (#1640): Bearer, or what the API wants — Token for Django REST Framework.
        String scheme = spec.config().getOrDefault("scheme", "Bearer");
        return new AuthProvider() {
            @Override public RestRequest apply(RestRequest r) {
                return token == null ? r : r.withCredentialHeader("Authorization", scheme + " " + token);
            }
            @Override public void probe() {
                if (Text.blank(token))
                    throw new AuthConfigException("Bearer token unavailable (env=" + envName + ")");
            }
        };
    }
}
