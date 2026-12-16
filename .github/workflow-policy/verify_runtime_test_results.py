"""Check required CI runtime cases, independent of Gradle task success."""

import argparse
from pathlib import Path
import re
import tempfile
import xml.etree.ElementTree as ET

E2E = "com.algorist.zMyBatis.e2e."
EXECUTION = "com.algorist.zMyBatis.execution."
ORDINARY = {
    E2E + "ZMyBatisSharedPostgreSqlE2ETest": {
        "registeredActionReachesProductionFailClosedPath",
        "registeredMutationDeclarationForcesPreviewWhenSettingDisabled",
        "registeredRawInterpolationForcesPreviewWhenSettingDisabled",
        "registeredJavaAnnotationRawInterpolationExecutesExactApprovedSql",
        "registeredActionExecutesZeroBindingQueryThroughRealDatabaseTools",
        "registeredActionSelectsTargetDatabaseIdVariant",
        "registeredActionExecutesMultiBindingPlanThroughNativeResult",
        "registeredActionExecutesBuiltInParameterTypeThroughNativeResult",
        "editorPopupMenuPreservesMapperContextForZeroAndBoundExecution",
        "savedCustomerMapperExecutesRepeatedlyWithoutChangingEditor",
        "registeredActionSwitchesSchemasOnSameBackendConnection",
        "registeredActionExecutesFullMultiStatementScript",
        "registeredActionReusesPersistedTargetAcrossLargeCrossDocumentMapperProject",
    }
}
RESTART = {
    E2E + "ZMyBatisStarterDriverE2ETest": {
        "restartedIdeReusesSameStarterConfigAndExactCandidateForPersistedExecution",
        "known262ThemeFailureIsStrictlyReportedOn263",
    }
}
DATAGRIP = {
    E2E + "ZMyBatisDataGripStarterDriverE2ETest": {
        "packagedPluginLoadsAndProductionServiceIsCallableOnDataGrip",
        "registeredXmlActionReachesTypedFailClosedBoundaryOnDataGrip",
        "registeredXmlBoundExecutionUsesNativeDatabaseToolsResultOnDataGrip",
    }
}
NATIVE = {
    EXECUTION + "NativePostgreSqlMaterializationRuntimeTest": {
        "testNativeMaterializedCommonScalarEnvelopeThroughDatabaseToolsOwnedSession",
        "testUncastBigintBindingMatchesStockMyBatisJdbcType",
        "testUncastScalarBindingsMatchStockMyBatisJdbcSemantics",
    },
    EXECUTION + "NativePostgreSqlPreflightRuntimeTest": {
        "testNativePreflightInvalidationRestoresConsoleWithoutDispatch",
    },
}
DIAGNOSTIC = {
    EXECUTION + "NativeConsoleBinaryAdmissionProbeTest": {
        "inventoryPinnedNativeDispatchBinaryMetadata",
        "inventoryConsoleTargetObservationSurface",
        "wrapperControlFlowRejectsUnrecognizedPrologue",
        "detectsIndependentSignatureAttributesAndExcludesCodeAnnotations",
    },
    EXECUTION + "NativeConsoleSelectionDifferentialProbeTest": {
        "testExplicitSingleStatementSelectionMatchesWrapperConsumer",
        "testLegacyExplicitMultiStatementSelectionMatchesFullModelAdmission",
        "testSameRangeDifferentModelIsRejected",
    },
}
HARNESS_FAILURE = re.compile(
    r"AsyncLog\.log|Worker exited due to exception|TestLoggerAssertionError|"
    r"IllegalStateException: Check failed"
)


def verify(directory, required, *, check_output=False):
    seen = {name: set() for name in required}
    suites = set()
    for report in sorted(directory.glob("TEST-*.xml")):
        root = ET.parse(report).getroot()
        name = root.get("name")
        if root.tag != "testsuite" or name not in seen or name in suites:
            raise ValueError("unexpected or duplicate test suite")
        suites.add(name)
        cases = root.findall("testcase")
        if (not cases or int(root.attrib["tests"]) != len(cases)
                or any(int(root.attrib[key]) for key in ("failures", "errors", "skipped"))):
            raise ValueError("incomplete or non-passing test suite")
        for case in cases:
            # Gradle/JUnit may append a parameter signature, including ().
            raw = case.attrib["name"]
            match = re.fullmatch(r"([A-Za-z_][A-Za-z0-9_]*)(?:\([^()]*\))?", raw)
            if (case.get("classname") != name or not match
                    or any(child.tag not in {"system-out", "system-err"} for child in case)):
                raise ValueError("unexpected or non-passing test case")
            method = match[1]
            if method in seen[name]:
                raise ValueError("duplicate test case")
            seen[name].add(method)
        if check_output:
            for element in root.iter():
                if element.tag in {"system-out", "system-err"}:
                    match = HARNESS_FAILURE.search("".join(element.itertext()))
                    if match:
                        raise ValueError("captured IntelliJ harness failure: " + match[0])
    for name, methods in required.items():
        if not methods <= seen[name]:
            raise ValueError("required test cases missing: " + name)
    return sum(map(len, seen.values()))


def verify_lane(lane, root):
    if lane == "diagnostic":
        return verify(root / "test", DIAGNOSTIC, check_output=True)
    if lane == "ordinary":
        return verify(root / "integrationTest", ORDINARY)
    if lane == "datagrip":
        return verify(root / "dataGripIntegrationTest", DATAGRIP)
    if lane == "restart":
        return (verify(root / "integrationTest", RESTART)
                + verify(root / "postgresMaterializationRuntimeTest", NATIVE, check_output=True))
    raise ValueError("unknown proof lane")


def self_test():
    def fixture(directory, required):
        directory.mkdir(parents=True)
        for name, methods in required.items():
            root = ET.Element("testsuite", name=name, tests=str(len(methods)),
                              failures="0", errors="0", skipped="0")
            for method in sorted(methods):
                ET.SubElement(root, "testcase", classname=name, name=method + "()")
            ET.ElementTree(root).write(directory / ("TEST-" + name + ".xml"))

    controls = 0
    for lane in ("ordinary", "restart", "datagrip", "diagnostic"):
        for fault in ("none", "missing", "partial", "skip", "failure", "duplicate", "foreign",
                      "malformed", "count", "captured"):
            if fault == "captured" and lane not in ("diagnostic", "restart"):
                continue
            with tempfile.TemporaryDirectory() as temp:
                root = Path(temp)
                if lane == "ordinary":
                    directory, required = root / "integrationTest", ORDINARY
                elif lane == "restart":
                    fixture(root / "integrationTest", RESTART)
                    directory, required = root / "postgresMaterializationRuntimeTest", NATIVE
                elif lane == "datagrip":
                    directory, required = root / "dataGripIntegrationTest", DATAGRIP
                else:
                    directory, required = root / "test", DIAGNOSTIC
                fixture(directory, required)
                report = sorted(directory.glob("TEST-*.xml"))[0]
                if lane == "restart" and fault == "captured":
                    report = directory / ("TEST-" + EXECUTION + "NativePostgreSqlPreflightRuntimeTest.xml")
                xml = ET.parse(report).getroot()
                case = xml.find("testcase")
                if fault == "missing":
                    report.unlink()
                elif fault == "malformed":
                    report.write_text("<broken", encoding="utf-8")
                elif fault != "none":
                    if fault == "partial":
                        xml.remove(case)
                        xml.set("tests", str(len(xml.findall("testcase"))))
                    elif fault in ("skip", "failure"):
                        ET.SubElement(case, "skipped" if fault == "skip" else "failure")
                    elif fault == "duplicate":
                        xml.append(ET.fromstring(ET.tostring(case)))
                        xml.set("tests", str(len(xml.findall("testcase"))))
                    elif fault == "foreign":
                        case.set("classname", "unexpected.Test")
                    elif fault == "count":
                        xml.set("tests", "0")
                    elif fault == "captured":
                        ET.SubElement(case, "system-err").text = "Worker exited due to exception"
                    ET.ElementTree(xml).write(report)
                try:
                    count = verify_lane(lane, root)
                except (ValueError, KeyError, ET.ParseError):
                    if fault == "none":
                        raise
                else:
                    if fault != "none":
                        raise AssertionError(f"{lane}/{fault} was accepted")
                    if count != {"ordinary": 13, "restart": 6, "datagrip": 3, "diagnostic": 7}[lane]:
                        raise AssertionError("wrong positive control count")
                controls += 1
    print(f"Runtime result verifier: {controls} controls passed")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("lane", nargs="?", choices=("ordinary", "restart", "datagrip", "diagnostic"))
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--root", type=Path, default=Path("build/test-results"))
    args = parser.parse_args()
    if args.self_test:
        self_test()
    elif args.lane:
        try:
            count = verify_lane(args.lane, args.root)
        except (ValueError, KeyError, ET.ParseError, OSError) as exc:
            # Do not print arbitrary test output or XML contents.
            raise SystemExit(f"Runtime result verification failed: {type(exc).__name__}") from None
        print(f"RUNTIME_PROOF_PASS lane={args.lane} cases={count}")
    else:
        parser.error("select a lane or --self-test")


if __name__ == "__main__":
    main()
