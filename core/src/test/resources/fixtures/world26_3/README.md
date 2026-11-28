# Minecraft 26.3 region fixtures

Generated on 2026-10-26 by a vanilla Minecraft 26.3 dedicated server (Fabric Loader 0.20.1, no world-changing mods),
fresh worlds, server stopped right after spawn preparation. Only the overworld `region/` files were copied.

| File | World | `region-file-compression` | Notes |
|---|---|---|---|
| `deflate/r.-1.0.mca` | random seed | `deflate` (default, compression id 2) | partially generated region at the spawn edge |
| `lz4/r.-1.-1.mca` | `level-seed=4242` | `lz4` (compression id 4) | spawn region |

Chunks have DataVersion 5023. Do not edit these files; tests derive corrupted variants from copies at runtime.
