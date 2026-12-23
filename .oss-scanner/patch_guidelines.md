# How we would like Session Android patches made

## Size and scope of a fix

- Fix the root cause and keep the change narrow. No refactoring, renaming or reformatting of code the
  fix does not need.
- If the same mistake occurs at sibling call sites, fix those too, in a shared helper where one fits.
- Fix a defect in the JNI wrapper or libsession in its own repository (`libsession-util-android`,
  `libsession`) and give that as a separate patch.

## Code style

- Match the file being changed.
- Kotlin for new code, following the official Kotlin style. The project has no formatter to run.
- Do not edit `res/values*/strings.xml` or `NonTranslatableStringConstants.kt`: they are generated.
  Reuse an existing string, or say which new one is needed.
- Write a comment only for what the code cannot show: why this approach is needed, or an ordering or
  lifetime that a later change could break. Do not restate the code or describe the change.
- Write comments in complete sentences that make sense on their own.
- Do not name people in comments, tests or commit messages.

## Tests

- Add a JVM unit test under `app/src/test/java`, next to the existing tests for that area. It should fail
  without the fix.
- Run it with `./gradlew :app:testPlayDebugUnitTest --tests '<class>'`.

## Branch and commit message

- Against `dev`.
- A plain imperative subject without a trailing period, at most 72 characters.
- One logical change per commit. Say in a short paragraph what was wrong and what the user-visible effect
  was.
- No attribution trailers.
