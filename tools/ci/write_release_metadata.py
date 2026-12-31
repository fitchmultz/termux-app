#!/usr/bin/env python3
"""Write the unsigned candidate contract or the signed release provenance."""

from __future__ import annotations

import argparse
import os
import sys
from pathlib import Path
from typing import Literal


class _ReleaseArguments(argparse.Namespace):
    # argparse populates only the fields of the selected subcommand.
    command: Literal["candidate", "provenance"]
    output: Path
    build_run: str
    unsigned_apk_sha256: str
    java_version: str
    source_commit: str
    source_tag: str
    version_name: str
    version_code: str
    signed_apk_sha256: str
    bootstrap_sha256: str
    certificate_sha256: str


def candidate_fields(args: _ReleaseArguments) -> dict[str, str]:
    return {
        "source_commit": os.environ["FOLD_SOURCE_COMMIT"],
        "workflow_commit": os.environ["WORKFLOW_COMMIT"],
        "build_run": args.build_run,
        "source_date_epoch": os.environ["SOURCE_DATE_EPOCH"],
        "release_tag": os.environ["REQUESTED_TAG"],
        "version_name": os.environ["FOLD_VERSION_NAME"],
        "version_code": os.environ["FOLD_VERSION_CODE"],
        "application_label": os.environ["FOLD_APPLICATION_LABEL"],
        "package_name": "com.termux",
        "supported_abis": os.environ["FOLD_SUPPORTED_ABIS"],
        "unsigned_apk_sha256": args.unsigned_apk_sha256,
        "bootstrap_sha256": os.environ["FOLD_BOOTSTRAP_SHA256"],
        "java": args.java_version,
        "runner_os": os.environ["RUNNER_OS"],
        "runner_arch": os.environ["RUNNER_ARCH"],
        "signed": "false",
    }


def provenance_fields(args: _ReleaseArguments) -> dict[str, str]:
    server_url = os.environ["GITHUB_SERVER_URL"]
    repository = os.environ["GITHUB_REPOSITORY"]
    run_id = os.environ["GITHUB_RUN_ID"]
    return {
        "source_commit": args.source_commit,
        "workflow_commit": os.environ["WORKFLOW_COMMIT"],
        "source_tag": args.source_tag,
        "workflow_run": f"{server_url}/{repository}/actions/runs/{run_id}",
        "build_run": args.build_run,
        "package": "com.termux",
        "version_name": args.version_name,
        "version_code": args.version_code,
        "application_label": "Termux Fold",
        "supported_abi": "arm64-v8a",
        "unsigned_apk_sha256": args.unsigned_apk_sha256,
        "signed_apk_sha256": args.signed_apk_sha256,
        "bootstrap_sha256": args.bootstrap_sha256,
        "certificate_sha256": args.certificate_sha256,
        "v1": "true",
        "v2": "true",
        "v3": "true",
        "v4": "false",
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    candidate = commands.add_parser("candidate")
    candidate.add_argument("output", type=Path)
    candidate.add_argument("build_run")
    candidate.add_argument("unsigned_apk_sha256")
    candidate.add_argument("java_version")
    provenance = commands.add_parser("provenance")
    provenance.add_argument("output", type=Path)
    provenance.add_argument("source_commit")
    provenance.add_argument("source_tag")
    provenance.add_argument("build_run")
    provenance.add_argument("version_name")
    provenance.add_argument("version_code")
    provenance.add_argument("unsigned_apk_sha256")
    provenance.add_argument("signed_apk_sha256")
    provenance.add_argument("bootstrap_sha256")
    provenance.add_argument("certificate_sha256")
    args = parser.parse_args(argv, namespace=_ReleaseArguments())
    output = args.output
    try:
        fields = (
            candidate_fields(args)
            if args.command == "candidate"
            else provenance_fields(args)
        )
        for key, value in fields.items():
            if "\n" in value or "\r" in value:
                raise ValueError(f"{key} must fit on one line")
        output.write_text(
            "".join(f"{key}={value}\n" for key, value in fields.items()),
            encoding="utf-8",
        )
    except (KeyError, OSError, ValueError) as error:
        sys.stderr.write(f"Cannot write {output}: {error}\n")
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
