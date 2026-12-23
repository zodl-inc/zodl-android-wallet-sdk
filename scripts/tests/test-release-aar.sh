# shellcheck shell=bash
# Sourced by run-tests.sh: the release AAR guard, tested in Python.

test_release_aar_guard() {
    local status=0
    python3 -I -B "${TESTS_DIR}/verify_release_aar_test.py" >"${SCRATCH}/release-aar.log" 2>&1 || status=$?
    # Also shown when tests were skipped, so that a missing readelf does not go unnoticed.
    if [ "$status" -ne 0 ] || grep -q 'skipped=' "${SCRATCH}/release-aar.log"; then
        cat "${SCRATCH}/release-aar.log" >&2
    fi
    assert_eq 0 "$status" "release AAR guard tests"
}
