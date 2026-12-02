# REVIEW.md (Sirentide)

How to review: read the diff against the classes below, then run the gate at the exact tip.
This file is what failure looks like in THIS repo. Add a class only when a real fix taught it.
The classes are where this repo has failed before, not a limit on what a reviewer may raise.

## What failure looks like here

- **Green that tested nothing:** the BrewShot browser pins assume-skip without Chrome, so a
  suite can pass having driven no browser. SIRENTIDE_REQUIRE_CHROME turns any skip into a failure.
- **Fail-open output:** a hostile label, math fragment or edge operator reaches the SVG live
  instead of degrading to the inert shell, or a degrade-retry reverses a rejection (e477c70).
  The output contract is the product.
- **Silent loss:** a label, statement or caveat is dropped and nothing names it, or `--strict`
  exits 0 on one arm (stdin, `--png`) while another arm fails correctly.
- **Docs and release claims drift:** type counts, version pins and shipped-vs-roadmap tense
  stop matching the source; release artifacts stop naming the exact tree they came from.

## Recurring classes (each taught by a real tip)

1. **A sanitizer enumerates a list and stops at a boundary.** Walking by char let
   supplementary-plane controls through (b6b2987); element names must follow the XML QName
   production, not a character list (4c94189). Check: does the fix remove the boundary or
   just extend the list?
2. **The foreign math-fragment seam trusts its input.** Fragments need structural and
   well-formedness proof before embedding (92bfbba, ece3040, e375a55).
3. **A parser or oracle accepts more than the emitted grammar.** Point patches recurred
   until a whole-grammar validator failed closed (199fd01, 7f4c4e0); a partially consumed
   edge operator must fail closed (c23ed4b).
4. **A flag intersection disarms a gate.** `--strict` was ignored on stdin (05e243d) and
   discarded under `--png` (88a215e); `render -` could not reach `--png` (82c16c0). Check:
   test the matrix of flags, not each flag alone.
5. **A budget or cap holds on some return paths only** (2689543, frame budget on every return).
   Check: enumerate every return, including degrade and early-exit paths.
6. **A guard is tested through its helper, not its call sites.** A test that calls the
   helper cannot see production stop calling it; a census over call sites, with a positive
   control on the count, is the fix (068c966, 7bc9c16, a3f2e2b; one episode, so thin).
7. **Breakage that `./gradlew test` cannot see.** An unqualified javadoc link broke CI
   while tests stayed green (854a9e8); the docker build broke silently on the source
   revision (8374246); doc counts went stale after a new type landed (ec6906b).

## Where to put extra depth

The math-fragment guard and label sanitization, the frames API and its degrade/retry path,
layout work budgets, CLI exit-code precedence, golden regeneration and the examples write
audit, build.gradle.kts release tasks, the Dockerfile and .dockerignore, and the CI workflow.
Test-only changes are not automatically low risk (BrewShot teardown race, 3c9c820).

## Required evidence

A verdict on code names, at the exact tip sha, the CI gate run and its test report count:
`SIRENTIDE_REQUIRE_CHROME=1 ./gradlew build --no-daemon --stacktrace` (from
.github/workflows/ci.yml; `build` includes javadoc and the golden audits). A release
verdict names `SIRENTIDE_REQUIRE_CHROME=1 ./gradlew releaseBuild`. "./gradlew test passed"
is not enough: it skips javadoc; and `build` skips the release checks, which only
`releaseBuild` runs. CI never builds the Docker image, so a Dockerfile, .dockerignore or
docker/ change also names the repo's own docker build and `docker/smoke-test.sh`.
A fix names its red-before test.
