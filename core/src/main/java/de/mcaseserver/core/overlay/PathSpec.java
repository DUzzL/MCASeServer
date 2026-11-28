package de.mcaseserver.core.overlay;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The NBT path of a {@code Path} overlay, in the syntax of MCA Selector: elements separated by {@code /} (with
 * {@code \} as escape for {@code /} and {@code \}), the first element is the chunk part ({@code region}, {@code poi}
 * or {@code entities}), {@code [n]} selects an element of a list, and a trailing {@code .size} asks for the size of a
 * compound, list or array instead of the number itself. Example: {@code region/sections/[0]/Y} or
 * {@code region/block_entities.size}.
 *
 * <p>Evaluation follows the original: a number tag gives its value, with {@code .size} a compound, list or array gives
 * its size, everything else (including a path that does not exist) gives 0.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.overlay.overlays.PathOverlay), MIT License. Differences: the
 * original drops a one-character last element while splitting (so {@code region/Y} is rejected there); empty elements,
 * unknown chunk parts and invalid escapes are errors here; the length of the path, of names and of indexes is limited;
 * number values are not truncated to 32 bits.
 *
 * @param root  {@code region}, {@code poi} or {@code entities}
 * @param nodes at least one element
 * @param size  true if the size of the target is wanted
 */
public record PathSpec(String root, List<Node> nodes, boolean size) {
	/** Longest accepted text of a path. */
	public static final int MAX_TEXT_LENGTH = 1024;
	/** Largest number of elements (without the chunk part). */
	public static final int MAX_NODES = 32;
	/** Longest accepted name element. */
	public static final int MAX_NAME_LENGTH = 256;
	/** Most digits of a list index. */
	public static final int MAX_INDEX_DIGITS = 9;

	private static final Set<String> ROOTS = Set.of("region", "poi", "entities");
	private static final String SIZE_SUFFIX = ".size";

	/** One step of a path. */
	public sealed interface Node permits Name, Index {
		/** The element as written in the {@code path} array of {@code overlays.json}: the name, or {@code [n]}. */
		String text();
	}

	/** Select a key of a compound. */
	public record Name(String name) implements Node {
		@Override
		public String text() {
			return name;
		}
	}

	/** Select an element of a list. */
	public record Index(int index) implements Node {
		@Override
		public String text() {
			return "[" + index + "]";
		}
	}

	public PathSpec {
		if (!ROOTS.contains(root)) {
			throw new OverlayFormatException("path must start with region, poi or entities, not \"" + root + "\"");
		}
		if (nodes.isEmpty()) {
			throw new OverlayFormatException("path needs at least one element after the chunk part");
		}
		if (nodes.size() > MAX_NODES) {
			throw new OverlayFormatException("path has more than " + MAX_NODES + " elements");
		}
		nodes = List.copyOf(nodes);
		for (Node node : nodes) {
			if (node instanceof Name n && (n.name().isEmpty() || n.name().length() > MAX_NAME_LENGTH)) {
				throw new OverlayFormatException("path element is empty or longer than " + MAX_NAME_LENGTH);
			}
			if (node instanceof Index i && i.index() < 0) {
				throw new OverlayFormatException("negative list index");
			}
		}
	}

	/**
	 * Parses the text of a path.
	 *
	 * @throws OverlayFormatException if the text is not a valid path
	 */
	public static PathSpec parse(String raw) {
		if (raw == null || raw.isEmpty()) {
			throw new OverlayFormatException("path is empty");
		}
		if (raw.length() > MAX_TEXT_LENGTH) {
			throw new OverlayFormatException("path is longer than " + MAX_TEXT_LENGTH + " characters");
		}
		List<String> elements = split(raw);
		if (elements.size() < 2) {
			throw new OverlayFormatException("path needs a chunk part and at least one element");
		}
		if (elements.size() - 1 > MAX_NODES) {
			throw new OverlayFormatException("path has more than " + MAX_NODES + " elements");
		}
		boolean size = false;
		String last = elements.getLast();
		if (last.endsWith(SIZE_SUFFIX)) {
			size = true;
			elements.set(elements.size() - 1, last.substring(0, last.length() - SIZE_SUFFIX.length()));
		}
		List<Node> nodes = new ArrayList<>(elements.size() - 1);
		for (int i = 1; i < elements.size(); i++) {
			nodes.add(node(elements.get(i)));
		}
		return new PathSpec(elements.getFirst(), nodes, size);
	}

	/** Builds a path from the parts stored in {@code overlays.json}; every node text is a name or {@code [n]}. */
	public static PathSpec of(String root, List<String> nodeTexts, boolean size) {
		if (nodeTexts.size() > MAX_NODES) {
			throw new OverlayFormatException("path has more than " + MAX_NODES + " elements");
		}
		List<Node> nodes = new ArrayList<>(nodeTexts.size());
		for (String text : nodeTexts) {
			nodes.add(node(text));
		}
		return new PathSpec(root, nodes, size);
	}

	private static Node node(String element) {
		if (element.isEmpty()) {
			throw new OverlayFormatException("empty path element");
		}
		if (element.length() >= 3 && element.charAt(0) == '[' && element.charAt(element.length() - 1) == ']') {
			String digits = element.substring(1, element.length() - 1);
			if (isDigits(digits)) {
				if (digits.length() > MAX_INDEX_DIGITS) {
					throw new OverlayFormatException("list index has more than " + MAX_INDEX_DIGITS + " digits");
				}
				return new Index(Integer.parseInt(digits));
			}
		}
		return new Name(element);
	}

	private static boolean isDigits(String text) {
		for (int i = 0; i < text.length(); i++) {
			if (text.charAt(i) < '0' || text.charAt(i) > '9') {
				return false;
			}
		}
		return !text.isEmpty();
	}

	/** Splits at unescaped {@code /} and resolves the escapes {@code \/} and {@code \\}. */
	private static List<String> split(String raw) {
		List<String> result = new ArrayList<>();
		StringBuilder current = new StringBuilder();
		for (int i = 0; i < raw.length(); i++) {
			char c = raw.charAt(i);
			if (c == '\\') {
				if (i + 1 >= raw.length() || (raw.charAt(i + 1) != '/' && raw.charAt(i + 1) != '\\')) {
					throw new OverlayFormatException("invalid escape sequence at position " + i);
				}
				current.append(raw.charAt(++i));
			} else if (c == '/') {
				result.add(current.toString());
				current.setLength(0);
			} else {
				current.append(c);
			}
			if (current.length() > MAX_NAME_LENGTH + SIZE_SUFFIX.length()) {
				throw new OverlayFormatException("path element is longer than " + MAX_NAME_LENGTH);
			}
		}
		result.add(current.toString());
		for (String element : result) {
			if (element.isEmpty()) {
				throw new OverlayFormatException("empty path element");
			}
		}
		return result;
	}

	/**
	 * The elements as the original keeps them in {@code multiValues}: the chunk part, every element, the last one with
	 * {@code .size} if the size is wanted. Names are not escaped.
	 */
	public List<String> elements() {
		List<String> result = new ArrayList<>(nodes.size() + 1);
		result.add(root);
		for (Node node : nodes) {
			result.add(node.text());
		}
		if (size) {
			result.set(result.size() - 1, result.getLast() + SIZE_SUFFIX);
		}
		return result;
	}

	/** The path as text that {@link #parse} reads back to an equal path. */
	public String format() {
		StringBuilder sb = new StringBuilder(root);
		for (Node node : nodes) {
			sb.append('/');
			if (node instanceof Name n) {
				for (int i = 0; i < n.name().length(); i++) {
					char c = n.name().charAt(i);
					if (c == '/' || c == '\\') {
						sb.append('\\');
					}
					sb.append(c);
				}
			} else {
				sb.append(node.text());
			}
		}
		if (size) {
			sb.append(SIZE_SUFFIX);
		}
		return sb.toString();
	}

	/**
	 * Evaluates the path below the root tag of the chunk part.
	 *
	 * @param part the decoded root of the part named by {@link #root()}, not {@code null}
	 * @return the number, or the size if {@link #size()}; 0 if the path does not lead to a matching tag
	 */
	public long evaluate(CompoundTag part) {
		Tag current = part;
		for (Node node : nodes) {
			if (node instanceof Name n) {
				if (!(current instanceof CompoundTag compound)) {
					return 0;
				}
				current = compound.get(n.name());
			} else if (node instanceof Index i) {
				if (!(current instanceof ListTag list) || i.index() >= list.size()) {
					return 0;
				}
				current = list.get(i.index());
			}
			if (current == null) {
				return 0;
			}
		}
		if (!size) {
			return current instanceof Tag.NumberTag number ? number.asLong() : 0;
		}
		return switch (current) {
			case CompoundTag compound -> compound.size();
			case ListTag list -> list.size();
			case Tag.ByteArrayTag array -> array.value().length;
			case Tag.IntArrayTag array -> array.value().length;
			case Tag.LongArrayTag array -> array.value().length;
			default -> 0;
		};
	}
}
