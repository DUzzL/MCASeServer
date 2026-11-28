package de.mcaseserver.core.filter;

import de.mcaseserver.core.selection.RegionCoord;
import java.util.List;
import java.util.Objects;

/**
 * Matches chunks inside at least one of a list of circles around chunk coordinates. Uses the slot coordinate of the
 * chunk; reads no chunk data.
 *
 * <p>A chunk is inside a circle if its distance to the centre is at most {@code radius + 0.3}. Value syntax:
 * {@code x;z;r[,x;z;r...]}.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.filter.filters.CircleFilter), MIT License. The region test is
 * exact (nearest and farthest point of the region) instead of the corner and edge heuristic of the original, which
 * could skip regions that the circle crosses without containing a corner or the centre side.
 *
 * @param comparator {@code contains} or {@code !contains}
 * @param circles    the circles, at least one
 */
public record CircleFilter(Comparator comparator, List<Circle> circles) implements Filter {

	/** A circle around a chunk coordinate. */
	public record Circle(int x, int z, int radius) {
		public Circle {
			if (radius < 0) {
				throw new IllegalArgumentException("radius must not be negative");
			}
		}

		private double limit() {
			return ((double) radius + 0.3) * ((double) radius + 0.3);
		}

		/** True if the chunk is inside the circle. */
		public boolean contains(int chunkX, int chunkZ) {
			double dx = (double) chunkX - x;
			double dz = (double) chunkZ - z;
			return dx * dx + dz * dz <= limit();
		}

		@Override
		public String toString() {
			return x + ";" + z + ";" + radius;
		}
	}

	public CircleFilter {
		Objects.requireNonNull(comparator, "comparator");
		if (!FilterType.CIRCLE.comparators().contains(comparator)) {
			throw new IllegalArgumentException("comparator " + comparator + " not allowed for filter type Circle");
		}
		circles = List.copyOf(circles);
		if (circles.isEmpty()) {
			throw new IllegalArgumentException("at least one circle is required");
		}
	}

	@Override
	public FilterType type() {
		return FilterType.CIRCLE;
	}

	private boolean inAnyCircle(int chunkX, int chunkZ) {
		for (Circle circle : circles) {
			if (circle.contains(chunkX, chunkZ)) {
				return true;
			}
		}
		return false;
	}

	@Override
	public boolean matches(Evaluation evaluation) {
		boolean inside = inAnyCircle(evaluation.data().coord().x(), evaluation.data().coord().z());
		return comparator == Comparator.CONTAINS ? inside : !inside;
	}

	@Override
	public RegionMatch matchRegion(RegionCoord region, FilterContext context) {
		int x0 = region.x() * 32;
		int z0 = region.z() * 32;
		int x1 = x0 + 31;
		int z1 = z0 + 31;
		boolean touches = false;
		boolean covers = false;
		for (Circle c : circles) {
			double limit = c.limit();
			double nearX = (double) Math.max(x0, Math.min(x1, c.x())) - c.x();
			double nearZ = (double) Math.max(z0, Math.min(z1, c.z())) - c.z();
			if (nearX * nearX + nearZ * nearZ <= limit) {
				touches = true;
			}
			double farX = Math.max(Math.abs((double) x0 - c.x()), Math.abs((double) x1 - c.x()));
			double farZ = Math.max(Math.abs((double) z0 - c.z()), Math.abs((double) z1 - c.z()));
			if (farX * farX + farZ * farZ <= limit) {
				covers = true;
			}
		}
		RegionMatch contains = covers ? RegionMatch.FULL : touches ? RegionMatch.PARTIAL : RegionMatch.NONE;
		return comparator == Comparator.CONTAINS ? contains : contains.negate();
	}

	@Override
	public String toString() {
		StringBuilder sb = new StringBuilder();
		for (Circle c : circles) {
			if (!sb.isEmpty()) {
				sb.append(',');
			}
			sb.append(c);
		}
		return "Circle " + comparator.query() + " " + FilterText.quote(sb.toString());
	}
}
