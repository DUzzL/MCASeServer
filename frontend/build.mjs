// Frontend build: bundles src/main.ts and src/styles.css into dist/ with
// content-hashed names, rewrites index.html and writes asset-manifest.json.
import { build } from "esbuild";
import { createHash } from "node:crypto";
import { readdir, readFile, rm, mkdir, writeFile } from "node:fs/promises";
import { dirname, join, relative, sep } from "node:path";
import { fileURLToPath } from "node:url";

const root = dirname(fileURLToPath(import.meta.url));
const src = join(root, "src");
const dist = join(root, "dist");

async function listFiles(dir) {
  const out = [];
  for (const entry of await readdir(dir, { withFileTypes: true })) {
    const full = join(dir, entry.name);
    if (entry.isDirectory()) out.push(...(await listFiles(full)));
    else if (entry.isFile()) out.push(full);
  }
  return out;
}

function sha256(buf) {
  return createHash("sha256").update(buf).digest("hex");
}

async function main() {
  // Remove stale output so old hashed files never ship.
  await rm(dist, { recursive: true, force: true });
  await mkdir(dist, { recursive: true });

  const result = await build({
    entryPoints: [join(src, "main.ts"), join(src, "styles.css")],
    outdir: dist,
    entryNames: "assets/app-[hash]",
    bundle: true,
    minify: true,
    sourcemap: false,
    target: "es2022",
    format: "esm",
    metafile: true,
    logLevel: "warning",
  });

  const outputs = Object.keys(result.metafile.outputs).map((p) =>
    relative(dist, join(root, p)).split(sep).join("/"),
  );
  const js = outputs.filter((p) => p.endsWith(".js"));
  const css = outputs.filter((p) => p.endsWith(".css"));
  if (js.length !== 1 || css.length !== 1) {
    throw new Error(`expected exactly one JS and one CSS output, got: ${outputs.join(", ")}`);
  }

  let html = await readFile(join(src, "index.html"), "utf8");
  for (const placeholder of ["%APP_JS%", "%APP_CSS%"]) {
    if (!html.includes(placeholder)) throw new Error(`index.html is missing ${placeholder}`);
  }
  html = html.split("%APP_JS%").join(js[0]).split("%APP_CSS%").join(css[0]);
  await writeFile(join(dist, "index.html"), html);

  const files = {};
  for (const file of (await listFiles(dist)).sort()) {
    const rel = relative(dist, file).split(sep).join("/");
    files[rel] = sha256(await readFile(file));
  }
  await writeFile(join(dist, "asset-manifest.json"), JSON.stringify({ files }, null, 2) + "\n");

  console.log(`built ${Object.keys(files).length} files + asset-manifest.json into dist/`);
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
