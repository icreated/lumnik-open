package io.lumnik.hub.process;

/**
 * #2425: one fault, one obligation. A Process held by another is silent for a key while that other Process — its
 * parent — is in its condition for it: a site gone dark holds its zones' coverage decisions. The parent's condition is
 * judged at the child's instant, on the parent's row whose match key is the child row's {@code key} column; once the
 * parent leaves it, a child still inside decides at its next evaluation.
 *
 * @param process the parent Process, by name, of the same tenant: a Process on the rows of an Entity matched by one column
 * @param key     the child row's column holding the parent row's match key
 */
public record HeldBy(String process, String key) {}
