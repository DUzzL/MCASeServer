package de.mcaseserver.core.nbt;

import de.mcaseserver.core.nbt.Tag.StringTag;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Mutable homogeneous NBT list. The element type is fixed by the first element (or explicitly for empty lists read
 * from disk) and enforced on every insert.
 */
public final class ListTag implements Tag {
	private TagType elementType;
	private final ArrayList<Tag> elements;

	public ListTag() {
		this(TagType.END, 0);
	}

	ListTag(TagType elementType, int initialCapacity) {
		this.elementType = Objects.requireNonNull(elementType, "elementType");
		this.elements = new ArrayList<>(initialCapacity);
	}

	@Override
	public TagType type() {
		return TagType.LIST;
	}

	/** Element type, {@link TagType#END} for an untyped empty list. */
	public TagType elementType() {
		return elementType;
	}

	public int size() {
		return elements.size();
	}

	public boolean isEmpty() {
		return elements.isEmpty();
	}

	public Tag get(int index) {
		return elements.get(index);
	}

	public CompoundTag getCompound(int index) {
		return elements.get(index) instanceof CompoundTag c ? c : null;
	}

	public String getString(int index) {
		return elements.get(index) instanceof StringTag s ? s.value() : null;
	}

	/** Unmodifiable view of all elements. */
	public List<Tag> elements() {
		return Collections.unmodifiableList(elements);
	}

	/** All elements that are instances of the given class (empty if the element type differs). */
	public <T extends Tag> List<T> iterateType(Class<T> type) {
		List<T> result = new ArrayList<>(elements.size());
		for (Tag tag : elements) {
			if (type.isInstance(tag)) {
				result.add(type.cast(tag));
			}
		}
		return result;
	}

	public void add(Tag tag) {
		checkType(tag);
		elements.add(tag);
	}

	public Tag set(int index, Tag tag) {
		// Validate the index first so a failed call cannot change the element type of an empty list.
		Objects.checkIndex(index, elements.size());
		checkType(tag);
		return elements.set(index, tag);
	}

	public Tag remove(int index) {
		return elements.remove(index);
	}

	public void clear() {
		elements.clear();
	}

	private void checkType(Tag tag) {
		Objects.requireNonNull(tag, "tag");
		if (tag.type() == TagType.END) {
			throw new IllegalArgumentException("end tag cannot be stored in a list");
		}
		if (elements.isEmpty()) {
			// An empty list adopts the type of its first element.
			elementType = tag.type();
			return;
		}
		if (tag.type() != elementType) {
			throw new IllegalArgumentException("list holds " + elementType + ", cannot add " + tag.type());
		}
	}

	@Override
	public ListTag copy() {
		ListTag copy = new ListTag(elementType, elements.size());
		for (Tag tag : elements) {
			copy.elements.add(tag.copy());
		}
		return copy;
	}

	@Override
	public boolean equals(Object o) {
		return o instanceof ListTag other && elementType == other.elementType && elements.equals(other.elements);
	}

	@Override
	public int hashCode() {
		return 31 * elementType.hashCode() + elements.hashCode();
	}

	@Override
	public String toString() {
		return "ListTag[" + elementType + ", size=" + elements.size() + "]";
	}
}
