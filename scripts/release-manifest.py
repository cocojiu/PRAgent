#!/usr/bin/env python3
"""Create and validate immutable release identities; provenance is verified with gh."""
import argparse
import copy
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys

WORKFLOW = ".github/workflows/release-images.yml"
DIGEST = re.compile(r"sha256:[a-f0-9]{64}\Z")
SHA = re.compile(r"[a-f0-9]{40}\Z")
REPOSITORY = re.compile(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+\Z")
IMAGE_REPOSITORY = re.compile(r"[a-z0-9][a-z0-9.-]*(?::[0-9]+)?/[a-z0-9][a-z0-9_./-]*\Z")
TAG = re.compile(r"[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}\Z")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def positive(value, name):
    require(type(value) is int and value > 0, f"Invalid {name}")


def trusted_ref(ref):
    return ref in ("refs/heads/main", "refs/heads/master") or bool(re.fullmatch(r"refs/tags/v[A-Za-z0-9_.-]+", ref or ""))


def read_json(path):
    require(Path(path).stat().st_size <= 1024 * 1024, "Release manifest exceeds one MiB")
    return json.loads(Path(path).read_text(encoding="utf-8"))


def write_json(path, value):
    Path(path).write_text(json.dumps(value, sort_keys=True, indent=2) + "\n", encoding="utf-8")


def frontend_progress_stream(manifest):
    features = manifest.get("features", {"frontendReviewProgressStream": False})
    require(isinstance(features, dict) and set(features) == {"frontendReviewProgressStream"}
            and type(features["frontendReviewProgressStream"]) is bool, "Invalid release feature options")
    return features["frontendReviewProgressStream"]


def requested_frontend_progress_stream():
    value = os.environ.get("VITE_REVIEW_PROGRESS_STREAM", "false")
    require(value in ("true", "false"), "Invalid frontend progress stream build option")
    return value == "true"


def requested_image_tag():
    tag = os.environ.get("IMAGE_TAG_INPUT", "")
    if tag and requested_frontend_progress_stream() and not tag.endswith("-sse"):
        tag += "-sse"
    require(not tag.endswith("-sse") or requested_frontend_progress_stream(), "SSE variant tag requires opt-in")
    require(not tag or TAG.fullmatch(tag), "Invalid variant image tag")
    return tag


def validate(manifest, target=False):
    require(isinstance(manifest, dict), "Release manifest must be a JSON object")
    frontend_progress_stream(manifest)
    for field in ("source", "schema", "images"):
        require(isinstance(manifest.get(field), dict), f"Invalid manifest {field} object")
    require(manifest.get("formatVersion") == 1, "Unsupported release manifest")
    require(SHA.fullmatch(manifest.get("gitSha", "")), "Invalid release Git SHA")
    require(TAG.fullmatch(manifest.get("version", "")), "Invalid release version")
    if "features" in manifest:
        require(frontend_progress_stream(manifest) == manifest["version"].endswith("-sse"),
                "Release version differs from frontend build variant")
    source = manifest["source"]
    require(REPOSITORY.fullmatch(source.get("repository", "")), "Invalid source repository")
    require(source.get("workflow") == WORKFLOW and trusted_ref(source.get("ref")), "Untrusted release workflow or ref")
    require(source.get("event") in ("push", "workflow_dispatch"), "Untrusted release event")
    positive(source.get("runId"), "source run ID")
    positive(source.get("runAttempt"), "source run attempt")
    for key in ("requiredVersion", "minimumRollbackVersion"):
        positive(manifest["schema"].get(key), key)
    require(manifest["schema"]["minimumRollbackVersion"] <= manifest["schema"]["requiredVersion"], "Invalid schema range")
    require(manifest.get("checks") == {"backendScan": "passed", "frontendScan": "passed", "backendSbom": "attested", "frontendSbom": "attested"}, "Release checks did not pass")
    for role in ("backend", "frontend"):
        image = manifest["images"].get(role)
        require(isinstance(image, dict) and isinstance(image.get("source"), dict), "Invalid image identity object")
        require(image["source"]["repository"] == f"ghcr.io/{source['repository'].lower()}-{role}", "Unexpected source image repository")
        require(DIGEST.fullmatch(image["source"]["digest"]), "Invalid source digest")
        require(DIGEST.fullmatch(image["imageId"]), "Invalid platform image identity")
        require(image["platform"] == "linux/amd64", "Unsupported release platform")
        if target:
            require(isinstance(image.get("target"), dict), "Invalid target identity object")
            require(IMAGE_REPOSITORY.fullmatch(image["target"]["repository"]), "Invalid target repository")
            require(DIGEST.fullmatch(image["target"]["digest"]), "Invalid target digest")
    if target:
        approval = manifest.get("approval")
        require(isinstance(approval, dict), "Invalid deployment approval object")
        require(approval.get("environment") == "production" and approval.get("repository") == source["repository"], "Untrusted deployment approval")
        require(approval.get("workflow") == WORKFLOW and trusted_ref(approval.get("ref")), "Untrusted approval workflow or ref")
        require(SHA.fullmatch(approval.get("gitSha", "")), "Invalid approval SHA")
        positive(approval.get("runId"), "approval run ID")
        positive(approval.get("runAttempt"), "approval run attempt")
    return manifest


def inspection(image, reference):
    metadata = json.loads(subprocess.check_output(["docker", "image", "inspect", reference], text=True, timeout=15))[0]
    repository = reference.split("@", 1)[0] if "@" in reference else reference.rsplit(":", 1)[0]
    require(IMAGE_REPOSITORY.fullmatch(repository), "Invalid inspected image repository")
    digests = {ref for ref in metadata["RepoDigests"] if ref.startswith(repository + "@")}
    require(len(digests) == 1, "Inspected image digest is missing or ambiguous")
    immutable = next(iter(digests))
    pinned_digest = immutable.split("@", 1)[1]
    require(DIGEST.fullmatch(pinned_digest), "Invalid inspected image digest")
    require("@" not in reference or reference == immutable, "Local image differs from requested digest")
    platform = {"os": metadata["Os"], "architecture": metadata["Architecture"]}
    require(platform == {"os": "linux", "architecture": "amd64"}, "Unsupported inspected image platform")
    verbose = json.loads(subprocess.check_output(["docker", "manifest", "inspect", "--verbose", immutable], text=True, timeout=45))
    entries = verbose if isinstance(verbose, list) else [verbose]
    matching = [entry for entry in entries if entry["Descriptor"].get("platform") == platform]
    require(len(matching) == 1, "Registry platform image is missing or ambiguous")
    entry = matching[0]
    descriptor = entry["Descriptor"]
    require(DIGEST.fullmatch(descriptor["digest"]), "Invalid registry platform digest")
    if not isinstance(verbose, list):
        require(descriptor["digest"] == pinned_digest, "Registry manifest differs from requested digest")
    manifests = [entry[key] for key in ("OCIManifest", "SchemaV2Manifest") if key in entry]
    require(len(manifests) == 1 and manifests[0]["schemaVersion"] == 2, "Unsupported registry manifest")
    config_digest = manifests[0]["config"]["digest"]
    require(DIGEST.fullmatch(config_digest), "Invalid registry configuration digest")
    # Classic Docker IDs identify the config; containerd IDs identify a manifest
    # or index. Bind either local representation to the same immutable image.
    if metadata["Id"] != config_digest:
        local_descriptor = metadata.get("Descriptor", {})
        require(metadata["Id"] == local_descriptor.get("digest") and metadata["Id"] in (pinned_digest, descriptor["digest"]),
                "Local image is unrelated to the registry platform image")
    feature_label = (metadata.get("Config") or {}).get("Labels") or {}
    feature_label = feature_label.get("io.repoguard.frontend.review-progress-stream", "false")
    require(feature_label in ("true", "false"), "Invalid inspected frontend build option")
    return {"Id": config_digest, "RuntimeId": metadata["Id"], "Os": metadata["Os"],
            "Architecture": metadata["Architecture"], "RepoDigests": [immutable],
            "FrontendReviewProgressStream": feature_label == "true"}


def inspect_images(args):
    write_json(args.output, [inspection("", reference) for reference in args.images])


def image_id(args):
    print(inspection("", args.image)["Id"])


def create_source(args):
    migrations = Path("repoguard-backend/src/main/resources/db/migration").glob("V*__*.sql")
    schema = max(int(path.name.split("__")[0][1:]) for path in migrations)
    manifest = {"formatVersion": 1, "gitSha": os.environ["GITHUB_SHA"], "version": os.environ["IMAGE_VERSION"],
                "source": {"repository": os.environ["GITHUB_REPOSITORY"], "workflow": WORKFLOW,
                           "runId": int(os.environ["GITHUB_RUN_ID"]), "runAttempt": int(os.environ["GITHUB_RUN_ATTEMPT"]),
                           "ref": os.environ["GITHUB_REF"], "event": os.environ["GITHUB_EVENT_NAME"]},
                "schema": {"requiredVersion": schema, "minimumRollbackVersion": 100},
                "checks": {"backendScan": "passed", "frontendScan": "passed", "backendSbom": "attested", "frontendSbom": "attested"},
                "features": {"frontendReviewProgressStream": requested_frontend_progress_stream()}, "images": {}}
    for role in ("backend", "frontend"):
        repository = f"ghcr.io/{os.environ['GITHUB_REPOSITORY'].lower()}-{role}"
        digest = os.environ[f"{role.upper()}_DIGEST"]
        require(DIGEST.fullmatch(digest), "Invalid build digest")
        reference = f"{repository}@{digest}"
        subprocess.run(["docker", "pull", reference], check=True, stdout=sys.stderr)
        metadata = inspection(role, reference)
        if role == "frontend":
            require(metadata["FrontendReviewProgressStream"] == frontend_progress_stream(manifest),
                    "Frontend image build option differs from release request")
        manifest["images"][role] = {"source": {"repository": repository, "digest": digest}, "imageId": metadata["Id"],
                                     "platform": f"{metadata['Os']}/{metadata['Architecture']}"}
    write_json(args.output, validate(manifest))


def api(path):
    return json.loads(subprocess.check_output(["gh", "api", path], text=True))


def verified_artifact(args):
    repository = os.environ["GITHUB_REPOSITORY"]
    require(REPOSITORY.fullmatch(repository) and re.fullmatch(r"[1-9][0-9]*", args.run_id), "Invalid artifact source")
    run = api(f"repos/{repository}/actions/runs/{args.run_id}")
    current_build = args.run_id == os.environ.get("GITHUB_RUN_ID") and args.kind == "source"
    require(run["path"] == WORKFLOW and run["head_repository"]["full_name"] == repository, "Untrusted source run")
    require(run["event"] in ("push", "workflow_dispatch"), "Untrusted source event")
    if not current_build:
        require(run["status"] == "completed" and run["conclusion"] == "success", "Source run has not succeeded")
    else:
        jobs = api(f"repos/{repository}/actions/runs/{args.run_id}/jobs?filter=latest&per_page=100")["jobs"]
        require(any(job["name"] == "Build and Push Images" and job["conclusion"] == "success" for job in jobs), "Current build job has not passed")
    prefix = "release-source-manifest" if args.kind == "source" else "approved-release-manifest"
    name = f"{prefix}-{run['id']}-{run['run_attempt']}"
    artifacts = api(f"repos/{repository}/actions/runs/{args.run_id}/artifacts?per_page=100")["artifacts"]
    require(any(a["name"] == name and not a["expired"] for a in artifacts), "Trusted manifest artifact unavailable")
    directory = Path(args.directory)
    directory.mkdir(parents=True, exist_ok=True)
    subprocess.run(["gh", "run", "download", args.run_id, "--repo", repository, "--name", name, "--dir", str(directory)], check=True)
    path = directory / ("release-source-manifest.json" if args.kind == "source" else "release-manifest.json")
    manifest = validate(read_json(path), args.kind == "approved")
    identity = manifest["source"] if args.kind == "source" else manifest["approval"]
    sha = manifest["gitSha"] if args.kind == "source" else identity["gitSha"]
    require(identity["repository"] == repository and identity["runId"] == run["id"] and identity["runAttempt"] == run["run_attempt"] and sha == run["head_sha"], "Manifest identity differs from source run")
    verified = json.loads(subprocess.check_output(["gh", "attestation", "verify", str(path), "--repo", repository,
                    "--signer-workflow", f"{repository}/{WORKFLOW}", "--source-digest", run["head_sha"],
                    "--source-ref", identity["ref"], "--deny-self-hosted-runners", "--format", "json"], text=True))
    invocation = f"https://github.com/{repository}/actions/runs/{run['id']}/attempts/{run['run_attempt']}"
    require(any(result["verificationResult"]["statement"]["predicate"]["runDetails"]["metadata"]["invocationId"] == invocation for result in verified), "Attestation belongs to a different run")
    if args.tag:
        require(manifest["version"] == args.tag, "Requested rollback tag differs from approved manifest")
    return path, manifest


def latest_probe(args):
    repository = os.environ["GITHUB_REPOSITORY"]
    runs = api(f"repos/{repository}/actions/workflows/release-images.yml/runs?branch=main&event=push&status=success&per_page=1")["workflow_runs"]
    require(runs, "No successful main release")
    path, manifest = verified_artifact(argparse.Namespace(run_id=str(runs[0]["id"]), kind="source",
                                                         directory=args.directory, tag=""))
    require(manifest["source"]["ref"] == "refs/heads/main" and manifest["source"]["event"] == "push",
            "Expected a release pushed on main")
    print(str(path))


def fetch(args, match_build_options=True):
    path, manifest = verified_artifact(args)
    if args.kind == "source":
        require(manifest["gitSha"] == os.environ["GITHUB_SHA"], "Reused build does not match current release SHA")
        if match_build_options:
            require(frontend_progress_stream(manifest) == requested_frontend_progress_stream(),
                    "Frontend build option differs from reused build")
            tag_input = requested_image_tag()
            require(not tag_input or manifest["version"] == tag_input, "Image tag override differs from reused build")
    print(str(path))
    return manifest


def resolve(args):
    run_id = os.environ.get("RELEASE_RUN_ID_INPUT", "")
    rollback = os.environ.get("DEPLOY_EXISTING_TAG", "")
    require(not rollback or run_id, "Rollback requires release_run_id of a successful approved manifest")
    require(not rollback or not requested_frontend_progress_stream(),
            "Rollback cannot override the approved frontend build option")
    requested_frontend_progress_stream()
    tag_input = requested_image_tag()
    if run_id:
        fetch(argparse.Namespace(run_id=run_id, kind="approved" if rollback else "source", directory=args.directory, tag=rollback))
    elif os.environ.get("GITHUB_EVENT_NAME") == "workflow_dispatch":
        runs = api(f"repos/{os.environ['GITHUB_REPOSITORY']}/actions/workflows/release-images.yml/runs?status=success&head_sha={os.environ['GITHUB_SHA']}&per_page=100")["workflow_runs"]
        for run in runs:
            artifacts = api(f"repos/{os.environ['GITHUB_REPOSITORY']}/actions/runs/{run['id']}/artifacts?per_page=100")["artifacts"]
            if any(a["name"] == f"release-source-manifest-{run['id']}-{run['run_attempt']}" and not a["expired"] for a in artifacts):
                positive(run["id"], "candidate source run ID")
                candidate_directory = Path(args.directory) / str(run["id"])
                manifest = fetch(argparse.Namespace(run_id=str(run["id"]), kind="source",
                    directory=candidate_directory, tag=""), match_build_options=False)
                if (frontend_progress_stream(manifest) == requested_frontend_progress_stream()
                        and (not tag_input or manifest["version"] == tag_input)):
                    run_id = str(run["id"])
                    Path(args.directory).mkdir(parents=True, exist_ok=True)
                    (Path(args.directory) / "release-source-manifest.json").write_bytes(
                        (candidate_directory / "release-source-manifest.json").read_bytes())
                    break
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        output.write(f"reuse_run_id={run_id}\nmanifest_kind={'approved' if rollback else 'source'}\n")


def promote(args):
    manifest = copy.deepcopy(validate(read_json(args.source)))
    metadata = read_json(args.inspections)
    require(len(metadata) == 2 and IMAGE_REPOSITORY.fullmatch(args.target_repository), "Invalid target inspection")
    for role, target in zip(("backend", "frontend"), metadata):
        image = manifest["images"][role]
        require(target["Id"] == image["imageId"] and f"{target['Os']}/{target['Architecture']}" == image["platform"], "Promotion changed the scanned platform image")
        if role == "frontend":
            option = target.get("FrontendReviewProgressStream", False)
            require(type(option) is bool and option == frontend_progress_stream(manifest),
                    "Promotion changed the frontend build option")
        digests = [ref.split("@", 1)[1] for ref in target["RepoDigests"] if ref.startswith(args.target_repository + "@")]
        require(len(set(digests)) == 1, "Target digest is missing or ambiguous")
        image["target"] = {"repository": args.target_repository, "digest": digests[0]}
    manifest["approval"] = {"environment": "production", "workflow": WORKFLOW, "repository": os.environ["GITHUB_REPOSITORY"],
                            "gitSha": os.environ["GITHUB_SHA"], "ref": os.environ["GITHUB_REF"],
                            "runId": int(os.environ["GITHUB_RUN_ID"]), "runAttempt": int(os.environ["GITHUB_RUN_ATTEMPT"])}
    write_json(args.output, validate(manifest, True))


def deployment_env(args):
    data = Path(args.manifest).read_bytes()
    require(re.fullmatch(r"[a-f0-9]{64}", args.sha256) and hashlib.sha256(data).hexdigest() == args.sha256, "Manifest integrity mismatch")
    manifest = validate(read_json(args.manifest), True)
    require(str(manifest["approval"]["runId"]) == args.approval_run_id, "Unexpected approval run")
    values = {"EXPECTED_RELEASE_SHA": manifest["gitSha"], "EXPECTED_RELEASE_VERSION": manifest["version"],
              "EXPECTED_SCHEMA_VERSION": str(manifest["schema"]["requiredVersion"])}
    for role in ("backend", "frontend"):
        image = manifest["images"][role]
        require(image["target"]["repository"] == args.target_repository, "Unexpected deployment registry")
        values[f"{role.upper()}_IMAGE"] = f"{image['target']['repository']}@{image['target']['digest']}"
        values[f"EXPECTED_{role.upper()}_IMAGE_ID"] = image["imageId"]
    print("\n".join(f"{key}={shlex.quote(value)}" for key, value in values.items()))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    probe = commands.add_parser("latest-probe")
    probe.add_argument("--directory", required=True)
    probe.set_defaults(function=latest_probe)
    source = commands.add_parser("create-source"); source.add_argument("--output", required=True); source.set_defaults(function=create_source)
    download = commands.add_parser("fetch"); download.add_argument("--run-id", required=True); download.add_argument("--kind", choices=("source", "approved"), required=True); download.add_argument("--directory", required=True); download.add_argument("--tag", default=""); download.set_defaults(function=fetch)
    resolver = commands.add_parser("resolve"); resolver.add_argument("--directory", required=True); resolver.set_defaults(function=resolve)
    promotion = commands.add_parser("promote"); promotion.add_argument("--source", required=True); promotion.add_argument("--inspections", required=True); promotion.add_argument("--target-repository", required=True); promotion.add_argument("--output", required=True); promotion.set_defaults(function=promote)
    images = commands.add_parser("inspect-images"); images.add_argument("--output", required=True); images.add_argument("images", nargs="+"); images.set_defaults(function=inspect_images)
    identity = commands.add_parser("image-id"); identity.add_argument("--image", required=True); identity.set_defaults(function=image_id)
    deployment = commands.add_parser("deployment-env"); deployment.add_argument("--manifest", required=True); deployment.add_argument("--sha256", required=True); deployment.add_argument("--target-repository", required=True); deployment.add_argument("--approval-run-id", required=True); deployment.set_defaults(function=deployment_env)
    args = parser.parse_args()
    try:
        args.function(args)
    except (ValueError, KeyError, TypeError, OSError, subprocess.SubprocessError) as error:
        parser.exit(1, f"Release manifest rejected: {error}\n")


if __name__ == "__main__":
    main()
