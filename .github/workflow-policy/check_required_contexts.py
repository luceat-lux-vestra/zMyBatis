#!/usr/bin/env python3
"""Required/staged-context drift check for merge-gate-policy.yml."""

from __future__ import annotations

import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from check_trust_boundary import Job, indent_of, workflow_has_pull_request_trigger, split_jobs  # noqa: E402

POLICY_FIELDS = {
    "producedBy": "produced_by",
    "job": "job",
    "components": "components",
    "trigger": "trigger",
}


def section_entries(policy_text: str, section_name: str) -> list[dict[str, str]]:
    """Parse the shallow required-check policy list without a YAML dependency."""
    lines = policy_text.splitlines()
    marker = f"{section_name}:"
    try:
        start = next(i for i, line in enumerate(lines) if line == marker)
    except StopIteration:
        return []

    entries: list[dict[str, str]] = []
    current: dict[str, str] | None = None
    for line in lines[start + 1:]:
        if line and not line[0].isspace():
            break

        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue

        if stripped.startswith("- context:"):
            if current is not None:
                entries.append(current)
            current = {
                "context": stripped[len("- context:"):].strip(),
                "produced_by": None,
                "job": None,
                "components": None,
                "trigger": None,
            }
            continue

        if current is None:
            continue

        for policy_key, entry_key in POLICY_FIELDS.items():
            prefix = f"{policy_key}:"
            if stripped.startswith(prefix):
                current[entry_key] = stripped[len(prefix):].strip()
                break

    if current is not None:
        entries.append(current)
    return entries


def required_entries(policy_text: str) -> list[dict[str, str]]:
    """Read required contexts from the checked-in policy."""
    return section_entries(policy_text, "requiredStatusChecks")


def staged_required_entries(policy_text: str) -> list[dict[str, str]]:
    return section_entries(policy_text, "stagedRequiredChecks")


def declared_components(
    entry: dict[str, str],
) -> tuple[list[str] | None, str | None]:
    raw = entry.get("components")
    if raw is None:
        return None, None
    if not (raw.startswith("[") and raw.endswith("]")):
        return None, "must be an inline [job, ...] list"

    body = raw[1:-1].strip()
    if not body:
        return [], None

    components = [item.strip() for item in body.split(",")]
    if any(not item for item in components):
        return None, "contains an empty job id"
    return components, None


def find_job(all_lines: list[str], job_id: str) -> Job | None:
    jobs_index = next((i for i, line in enumerate(all_lines) if line.rstrip() == "jobs:"), None)
    if jobs_index is None:
        return None
    for job in split_jobs(all_lines):
        if job.name == job_id:
            job.start = next(
                i for i in range(jobs_index, len(all_lines))
                if all_lines[i].rstrip() == f"  {job_id}:"
            )
            return job
    return None


def job_name_field(job: Job) -> str | None:
    for line in job.lines:
        stripped = line.strip()
        if stripped.startswith("name:"):
            return stripped[len("name:"):].strip()
    return None


def job_if_value(job: Job) -> str | None:
    baseline = next((indent_of(line) for line in job.lines if line.strip()), None)
    if baseline is None:
        return None
    for line in job.lines:
        if not line.strip() or indent_of(line) != baseline:
            continue
        stripped = line.strip()
        if stripped.startswith("if:"):
            return stripped[len("if:"):].strip()
    return None


def job_needs(job: Job) -> set[str]:
    baseline = next((indent_of(line) for line in job.lines if line.strip()), None)
    if baseline is None:
        return set()
    for line in job.lines:
        if not line.strip() or indent_of(line) != baseline:
            continue
        stripped = line.strip()
        if stripped.startswith("needs:"):
            value = stripped[len("needs:"):].strip()
            if not (value.startswith("[") and value.endswith("]")):
                return set()
            return {item.strip() for item in value[1:-1].split(",") if item.strip()}
    return set()


def trigger_has_path_filter(all_lines: list[str], trigger: str) -> bool:
    try:
        index = next(i for i, line in enumerate(all_lines) if line.strip() == f"{trigger}:")
    except StopIteration:
        return False
    trigger_indent = indent_of(all_lines[index])
    for line in all_lines[index + 1:]:
        if not line.strip():
            continue
        if indent_of(line) <= trigger_indent:
            break
        if re.match(r"^\s*paths(-ignore)?:", line):
            return True
    return False


def has_target_trigger(all_lines: list[str]) -> bool:
    return any(re.match(r"^\s*pull_request_target:\s*(?:#.*)?$", line) for line in all_lines)


def check_entry(entry: dict[str, str], repo_root: Path, classification: str) -> list[str]:
    failures: list[str] = []
    context, produced_by, job_id = entry["context"], entry["produced_by"], entry["job"]
    workflow_path = repo_root / produced_by
    if not workflow_path.is_file():
        return [f"{classification} '{context}': producedBy workflow {produced_by} does not exist"]

    all_lines = workflow_path.read_text(encoding="utf-8").splitlines()
    job = find_job(all_lines, job_id)
    if job is None:
        return [f"{classification} '{context}': no job '{job_id}' found in {produced_by}"]

    name = job_name_field(job)
    # Exact pair only. All PR revisions and explicit full requests retain
    # the same always() gate. Other label events publish no required check.
    label_gate = (
        context == "Merge Gate" and job_id == "mergeGate"
        and name == "${{ github.event.action == 'labeled' && github.event.label.name != 'run-full-e2e' && 'Unrelated label' || 'Merge Gate' }}"
        and job_if_value(job) == "always() && (github.event.action != 'labeled' || github.event.label.name == 'run-full-e2e')"
    )
    if name != context and not label_gate:
        failures.append(f"'{context}': job '{job_id}' in {produced_by} has name '{name}', expected '{context}'")

    components, components_error = declared_components(entry)
    if components_error is not None:
        failures.append(
            f"'{context}': policy components declaration {components_error}"
        )
    elif context == "Merge Gate" and components is None:
        failures.append(
            "'Merge Gate': policy entry must declare a non-empty components list"
        )
    elif components is not None:
        if not components:
            failures.append(
                f"'{context}': policy components declaration must not be empty"
            )
        elif len(set(components)) != len(components):
            failures.append(
                f"'{context}': policy components declaration contains duplicates: {components!r}"
            )
        else:
            expected_needs = set(components)
            actual_needs = job_needs(job)
            if actual_needs != expected_needs:
                failures.append(
                    f"'{context}': policy components={sorted(expected_needs)!r}, "
                    f"workflow needs={sorted(actual_needs)!r}"
                )

    job_if = job_if_value(job)
    if not label_gate and job_if not in (None, "${{ always() }}", "always()"):
        failures.append(
            f"'{context}': job '{job_id}' in {produced_by} has conditional if={job_if!r}; "
            "only an unconditional job or exact always() aggregate is allowed"
        )

    trigger = entry.get("trigger") or "pull_request"
    if trigger not in {"pull_request", "pull_request_target"}:
        failures.append(f"'{context}': unsupported required-context trigger '{trigger}'")
        return failures
    if trigger == "pull_request_target":
        failures.append(f"'{context}': required and staged gates must use unprivileged pull_request")
        return failures

    has_trigger = workflow_has_pull_request_trigger(all_lines) if trigger == "pull_request" else has_target_trigger(all_lines)
    if not has_trigger:
        failures.append(f"'{context}': {produced_by} has no {trigger} trigger")
    elif trigger_has_path_filter(all_lines, trigger):
        failures.append(f"'{context}': {produced_by}'s {trigger} trigger has a paths/paths-ignore filter")

    return failures


def main(argv: list[str]) -> int:
    if len(argv) != 2:
        print("usage: check_required_contexts.py <merge-gate-policy.yml> <repo-root>", file=sys.stderr)
        return 2

    policy_path = Path(argv[0])
    repo_root = Path(argv[1])
    policy_text = policy_path.read_text(encoding="utf-8")
    required = required_entries(policy_text)
    staged = staged_required_entries(policy_text)
    if not required:
        print(f"no requiredStatusChecks entries found in {policy_path}", file=sys.stderr)
        return 2

    failures: list[str] = []
    for entry in required:
        failures.extend(check_entry(entry, repo_root, "required"))
    for entry in staged:
        failures.extend(check_entry(entry, repo_root, "staged"))

    if failures:
        print("merge-gate-policy.yml required-context drift:")
        for failure in failures:
            print(f"  {failure}")
        return 1

    print(f"OK: {len(required)} required and {len(staged)} staged-required contexts match their producing workflows.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
