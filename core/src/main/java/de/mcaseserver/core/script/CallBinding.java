package de.mcaseserver.core.script;

import groovy.lang.Binding;
import groovy.lang.MissingPropertyException;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Variables of one script call: values of the call itself (resolved lazily, the first access computes them) on top
 * of the state shared by all calls of a {@link ScriptSession}. Assigning an undeclared variable in a script stores it
 * in the shared state, so it survives from one call to the next; the call variables are private to the call. One
 * instance is used by one thread only; the shared map is synchronised.
 */
final class CallBinding extends Binding {
	private final Map<String, Supplier<Object>> lazy;
	private final Map<String, Object> resolved = new HashMap<>();
	private final Map<String, Object> shared;

	CallBinding(Map<String, Supplier<Object>> lazy, Map<String, Object> shared) {
		this.lazy = lazy;
		this.shared = shared;
	}

	@Override
	public Object getVariable(String name) {
		if (lazy.containsKey(name)) {
			if (!resolved.containsKey(name)) {
				resolved.put(name, lazy.get(name).get());
			}
			return resolved.get(name);
		}
		synchronized (shared) {
			if (shared.containsKey(name)) {
				return shared.get(name);
			}
		}
		throw new MissingPropertyException(name, getClass());
	}

	@Override
	public void setVariable(String name, Object value) {
		if (lazy.containsKey(name)) {
			resolved.put(name, value);
			return;
		}
		shared.put(name, value);
	}

	@Override
	public boolean hasVariable(String name) {
		synchronized (shared) {
			return lazy.containsKey(name) || shared.containsKey(name);
		}
	}

	@Override
	public Map<String, Object> getVariables() {
		Map<String, Object> all = new HashMap<>();
		synchronized (shared) {
			all.putAll(shared);
		}
		for (String name : lazy.keySet()) {
			all.put(name, getVariable(name));
		}
		return all;
	}
}
