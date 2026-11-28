package de.mcaseserver.web.api;

import de.mcaseserver.core.selection.Selection;
import de.mcaseserver.web.ops.SelectionCodec;
import java.util.UUID;

/**
 * Reads the selection of a request: either the base64 selection itself or {@code filterResultId}, the result of a
 * filter run kept on the server (so large filter results never travel back and forth through the browser).
 */
final class SelectionInput {
	static final int MAX_SELECTION_CHARS = 4 * 1024 * 1024;

	private volatile FilterApi filters;

	void useFilterResults(FilterApi filterApi) {
		this.filters = filterApi;
	}

	/**
	 * Reads the named selection field.
	 *
	 * @param field name of the base64 field; only the main field {@code selection} may be replaced by a filter result
	 * @throws SelectionCodec.InvalidSelection if the value is malformed or the filter result is unknown or expired
	 */
	Selection read(JsonBody body, String field, UUID account) throws SelectionCodec.InvalidSelection {
		String resultId = field.equals("selection") ? body.string("filterResultId", 64) : null;
		if (resultId != null) {
			FilterApi filterApi = filters;
			Selection selection = filterApi == null ? null : filterApi.resultSelection(resultId, account);
			if (selection == null) {
				throw new SelectionCodec.InvalidSelection("unknown_filter_result");
			}
			return selection;
		}
		return SelectionCodec.decode(body.string(field, MAX_SELECTION_CHARS));
	}
}
