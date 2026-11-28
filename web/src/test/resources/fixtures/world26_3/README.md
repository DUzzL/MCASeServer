# Minecraft 26.3 region fixtures (copy)

Byte-identical copies of the files in `core/src/test/resources/fixtures/world26_3/` (see the README there for how they
were produced by a vanilla Minecraft 26.3 server). They are copied here so the web tests do not depend on the core test
classpath. Tests copy them into temporary worlds; never edit these files.

| File | Compression |
|---|---|
| `deflate/r.-1.0.mca` | zlib (id 2), partially generated region |
| `lz4/r.-1.-1.mca` | lz4 (id 4), spawn region |
