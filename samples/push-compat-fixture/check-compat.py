"""Run with python3 check-compat.py {api,binary,references} [extra Gradle options]."""

import re
import subprocess
import sys
from pathlib import Path
from tempfile import TemporaryDirectory
from zipfile import ZipFile


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
FIXTURE = ":samples:push-compat-fixture:"


def gradle(*args, expect_failure=False):
    return subprocess.run(
        [ROOT / "gradlew", "--console=plain", *sys.argv[2:], *args],
        cwd=ROOT, check=not expect_failure, text=True,
        stdout=subprocess.PIPE if expect_failure else None, stderr=subprocess.STDOUT,
    )


def signatures(dump):
    # Compare members *under their declaring class*, not just a bag of method names.
    result = set()
    owner = None
    for line in dump.read_text().splitlines():
        line = line.strip()
        if line.endswith("{"):
            owner = line
            result.add(owner)
        elif line == "}":
            owner = None
        elif line and owner:
            result.add(f"{owner} {line}")
    if not any("/HightouchPush " in s and " identify " in s for s in result):
        raise SystemExit(f"Missing HightouchPush.identify in {dump}")
    return result


def check_java_surface(aar, work):
    # Kotlin visibility alone does not protect Java. Inspect the actual classfile flags,
    # including top-level extension methods which don't live on the facade or builder.
    with ZipFile(aar) as archive:
        jar = archive.extract("classes.jar", work)
    with ZipFile(jar) as archive:
        classes = [name[:-6].replace("/", ".") for name in archive.namelist()
                   if re.fullmatch(r"com/hightouch/analytics/kotlin/push/[^/$]+(?:\$Builder)?\.class", name)]
    output = subprocess.check_output(["javap", "-public", "-v", "-classpath", jar, *classes], text=True)
    suspend_count = 0
    facade = False
    declaration = ""
    for line in output.splitlines():
        if line.startswith("Classfile "):
            facade = line.endswith("/HightouchPush.class")
        if line.startswith("  public "):
            declaration = line
        if not line.startswith("    flags:"):
            continue
        if "setMobileRegionInternal" in declaration:
            raise SystemExit(f"Obsolete activation method: {declaration}")
        suspend = facade and "kotlin.coroutines.Continuation" in declaration
        if suspend and re.search(r" (identify|getSubscription|prepareSubscriptionUpdate|"
                                 r"updateSubscription|getGuestSubscription|updateGuestSubscription)\(", declaration):
            suspend_count += 1
        if suspend or re.search(r"MobileBaseUrl|MobileDiagnostics|mobileHealthCheck", declaration):
            if "ACC_SYNTHETIC" not in line:
                raise SystemExit(f"Unexpected Java-visible method: {declaration}")
    if suspend_count != 7:
        raise SystemExit(f"Expected 7 synthetic suspend methods, found {suspend_count}")


def api(work):
    # pre-mobile.api is the Kotlin 2.4.21 dump of main at a27bc46c71c630d00613d6447834ca65b39775a8.
    # To reproduce it, run the same -I ... :android-push:updateKotlinAbi on that checkout.
    gradle("-I", HERE / "abi.init.gradle", ":android-push:updateKotlinAbi", ":android-push:bundleReleaseAar")
    dump = ROOT / "android-push/build/compat-api/android-push.api"
    print(f"Current API dump: {dump}")
    before = signatures(HERE / "pre-mobile.api")
    current = signatures(dump)
    if before - current:
        raise SystemExit("Removed or changed API:\n" + "\n".join(sorted(before - current)))
    if any("setMobileRegionInternal" in s for s in current):
        raise SystemExit("Unexpected internal region setter in current API")
    check_java_surface(ROOT / "android-push/build/outputs/aar/android-push-release.aar", work)
    print(f"Preserved {len(before)} API entries; added {len(current - before)}.")


def references():
    # The external catalog host opts in to the same three calls as QaReferences.kt.
    gradle("-PpushE2E", FIXTURE + "assembleDebug", ":samples:push-e2e-host:compileDebugAndroidTestKotlin")
    invalid = gradle("-PpushCompatAmbiguous", FIXTURE + "compileDebugKotlin", expect_failure=True)
    errors = re.findall(r"UntypedReferences\.kt:(\d+):.*ambigu", invalid.stdout, re.IGNORECASE)
    if not invalid.returncode or len(set(errors)) != 2:
        raise SystemExit("Expected ambiguity for both untyped references:\n" + invalid.stdout)
    print("Typed references and map compile; both untyped references are ambiguous as documented.")

    invalid = gradle("-PpushCompatQa", FIXTURE + "compileDebugKotlin", expect_failure=True)
    source = (HERE / "src/qa/java/QaReferences.kt").read_text().splitlines()
    calls = {"setMobileBaseUrlOverride", "mobileDiagnostics", "mobileHealthCheck"}
    message = ("This API is for Hightouch SDK modules only. "
               "Apps using the push SDK should call HightouchPush instead.")
    # Match the exact error at each call, not just a failed build or three errors on one API.
    call_sites = {i: call for i, line in enumerate(source, 1) for call in calls if f".{call}" in line}
    errors = re.findall(r"^e: .*", invalid.stdout, re.MULTILINE)
    rejected = set()
    for error in errors:
        match = re.fullmatch(r"e: (?:.*[/\\])?QaReferences\.kt:(\d+):\d+ (.*)", error)
        if match and match[2] == message:
            rejected.add(call_sites.get(int(match[1])))
    if not invalid.returncode or len(errors) != len(calls) or rejected != calls:
        raise SystemExit("Expected one InternalHightouchApi error per QA call:\n" + invalid.stdout)
    print("All three QA calls compile with opt-in and require it from ordinary Kotlin consumers.")


if __name__ == "__main__":
    if sys.argv[1:2] == ["binary"]:
        gradle("-PpushCompatBinary", FIXTURE + "testDebugUnitTest",
               "--tests", "com.hightouch.compat.BinaryCompatibilityTest")
    elif sys.argv[1:2] == ["api"]:
        with TemporaryDirectory() as tmp:
            api(Path(tmp))
    elif sys.argv[1:2] == ["references"]:
        references()
    else:
        raise SystemExit(__doc__)
