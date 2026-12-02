# Dependency verification

Gradle builds this project with dependency verification enabled:
`gradle/verification-metadata.xml` pins the SHA-256 of every artifact the build
downloads, and a build fails when an artifact is missing from that file. That is
what stops a tampered or swapped artifact from reaching a release.

The trade-off is that every dependency bump — Dependabot's included — needs the
new checksums recorded. Dependabot cannot update the file itself.

## Bumping a dependency

1. Apply the version change (merge the Dependabot branch locally, or edit
   `gradle/libs.versions.toml` / the version catalog by hand).
2. Run `scripts/update-verification-metadata.sh`. It resolves the same task set
   the CI gate runs, so a component the build needs cannot stay unhashed.
3. Review the diff of `gradle/verification-metadata.xml`: the added `<component>`
   entries must match the versions you bumped and nothing else.
4. Commit the metadata together with the bump, and push.

A pull request that bumps a dependency without the metadata fails at the first
resolution that needs the new artifact — *Warm the Gradle configuration* for a
plugin bump (as with `com.android.application` 9.5.3 in #36), the build step for a
library bump — with `Dependency verification failed` naming the artifact it could
not verify. That message means step 2 was skipped.

## When the pin is intentional

Adding an artifact to `verification-metadata.xml` is a trust decision, so keep the
diff reviewable: prefer the generated entries verbatim over hand-written ones, and
never add `<trusting>` rules for a whole group or repository — that turns the check
off for everything the coordinate can resolve to.
