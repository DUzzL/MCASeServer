package de.mcaseserver.core.change;

/**
 * The fields a change text can set. {@link #fieldName()} is the name used in the text.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.changer.FieldType), MIT License. {@link #CUSTOM} and
 * {@link #SCRIPT} run arbitrary code: the parser refuses them with the error "scripts disabled" unless it is given an
 * enabled script engine.
 */
public enum FieldType {
	DATA_VERSION("DataVersion"),
	INHABITED_TIME("InhabitedTime"),
	TIMESTAMP("Timestamp"),
	COMPRESSION("Compression"),
	LAST_UPDATE("LastUpdate"),
	STATUS("Status"),
	BIOME("Biome"),
	REPLACE_BLOCKS("ReplaceBlocks"),
	DELETE_ENTITIES("DeleteEntities"),
	DELETE_SECTIONS("DeleteSections"),
	FIX_STATUS("FixStatus"),
	FIX_HEIGHTMAPS("FixHeightmaps"),
	DELETE_STRUCTURE_REFERENCE("DeleteStructureReference"),
	PREVENT_RETROGEN("PreventRetrogen"),
	FORCE_BLEND("ForceBlend"),
	REMOVE_LIGHTING_INFO("RemoveLightingInfo"),
	LIGHT_POPULATED("LightPopulated"),
	FIX_STRUCTURE_REFERENCES("FixStructureReferences"),
	CUSTOM("Custom"),
	SCRIPT("Script");

	private final String fieldName;

	FieldType(String fieldName) {
		this.fieldName = fieldName;
	}

	public String fieldName() {
		return fieldName;
	}

	/** The field type with this exact name, or {@code null}. */
	public static FieldType byName(String name) {
		for (FieldType type : values()) {
			if (type.fieldName.equals(name)) {
				return type;
			}
		}
		return null;
	}

	/** True for the fields of the original that run arbitrary code ({@code Custom}, {@code Script}); they need an enabled script engine. */
	public static boolean isScriptField(String name) {
		return "Custom".equals(name) || "Script".equals(name);
	}
}
