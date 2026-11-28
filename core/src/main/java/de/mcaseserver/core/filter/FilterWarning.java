package de.mcaseserver.core.filter;

/**
 * A problem in a filter query that does not prevent parsing, for example a block name that is not in the known list.
 *
 * @param position zero-based index in the query text where the value starts
 * @param message  human-readable description
 */
public record FilterWarning(int position, String message) {
}
