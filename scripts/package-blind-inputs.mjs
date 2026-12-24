// Build only the operator-approved, label-free diagnostic inputs. Never copy the source fixture itself.
import { createHash } from "node:crypto";
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";

const [directory, revision] = process.argv.slice(2);
if (!directory || !/^[a-f0-9]{40}$/.test(revision ?? "")) throw Error("Missing output directory or revision");
const fixture = new URL("../repoguard-backend/src/test/resources/review-quality/behavior-pairs.json", import.meta.url);
const { pairs } = JSON.parse(readFileSync(fixture, "utf8"));
const inputs = pairs.flatMap(pair => [pair.introduced, pair.repaired]);
const samples = [2, 7, 1, 4, 6, 3, 0, 5].map((index, offset) => {
  const { path, patch } = inputs[index];
  return { id: "case-0" + (offset + 1), filename: path, patch };
});
const fingerprint = createHash("sha256").update(JSON.stringify(samples)).digest("hex");
if (fingerprint !== "a383d16aa02e0d88910a9f1fd115eb3cf622c0c7a7cb935e29b63c3861c3aaa5") throw Error("Blind inputs changed. Review the samples and independent scoring key.");
mkdirSync(directory);
const save = (file, value) => writeFileSync(join(directory, file), JSON.stringify(value) + "\n", { flag: "wx" });
const sampleFiles = samples.map(sample => {
  const name = sample.id + ".json";
  save(name, sample);
  return name;
});
save("manifest.json", {
  datasetId: "behavior-blind", datasetVersion: "1.0.0", datasetKind: "BLIND_DIAGNOSTIC",
  sourceRepositoryCount: 1, sampleCount: samples.length, fixedRegressionSamples: samples.length,
  rollingObservationSamples: 0, authorized: true, anonymized: false, humanReviewed: false,
  sampleFingerprint: fingerprint, provider: "dashscope", model: "qwen3.7-plus", promptVersion: "review-prompt-v5",
  contextVersion: "review-context-v2", schemaVersion: "review-schema-v2", chunkPolicyVersion: "diff-unified-3-v1",
  temperature: 0.2, ruleVersion: "built-in-rules-v1", codeRevision: revision,
  verifierVersion: "finding-verifier-v2", aggregationVersion: "server-risk-v2", sampleFiles, minimumSamples: 0
});
