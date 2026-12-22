# Releasing nRF Connect Device Manager

A release is made by the **Release** GitHub Action. It runs the unit tests, generates the documentation,
creates the tag, publishes the libraries to Maven Central, deploys the sample app to Google Play
(Internal track) and creates the GitHub release. The version of the release is the name of the tag, e.g.
`3.5.0-alpha01`. It can also release only the libraries or only the app (see
[Release types](#release-types)).

## How to release

1. Merge everything that should be released to `main` and make sure the **Unit tests** workflow passed
   on the last pull request.
2. Open **Actions → Release → Run workflow**.
3. Choose the branch in **Use workflow from**, e.g. `main`.
4. Enter the **version**, e.g. `3.5.0-alpha01`, and choose the **Release type** (see
   [Release types](#release-types)). To try the release first, tick **Dry run**
   (see [Dry run](#dry-run)). Run the workflow.

The workflow runs in stages. Each one is a job that depends on the previous one, so the graph of the
run shows which stage failed:

1. **Check.** Checks that it runs on a branch, that the version looks like `3.5.0` or
   `3.5.0-alpha01` (`3.4.0.1` for an **app only** release, whose library version `3.4.0` must have
   been released), and that the tag does not exist yet. The summary of the run shows the parameters
   of the release and the stages that will run.
2. **Test.** Runs the unit tests (`./gradlew testDebugUnitTest`) for every release type. The merge
   commit of a pull request was not tested by the **Unit tests** workflow, as that one runs on pull
   requests.
3. **Docs.** Runs `./gradlew dokkaGenerate` for the given version and commits the result to the
   branch as `Docs for <version>`. The documentation is written to `docs/html`, which is published
   by GitHub Pages. Skipped for an **app only** release.
4. **Tag.** Creates the tag `<version>` on the commit with the documentation, and pushes it.
5. **Publish** and **Deploy**, which run in parallel:
   * **Publish** builds the tag, publishes all the libraries and releases the staging repository on
     Maven Central.
   * **Deploy** builds the signed app bundle from the tag and uploads it to the Internal track of
     Google Play using Fastlane (`bundle exec fastlane deployInternal`).
   Depending on the [release type](#release-types), one of them may be skipped.
6. **GitHub release.** Runs when **Publish** and **Deploy** succeeded or were skipped. It creates
   the GitHub release for the tag, with the notes generated from the pull requests merged since the
   previous tag. Versions with a suffix, e.g. `3.5.0-alpha01`, are marked as pre-releases. The release
   of an **app only** version is not marked as the latest one.

Pushing a tag does not start the **Release** workflow, and the only way to release is to run it.

After the workflow finished:

* check that **Publish**, **Deploy** and **GitHub release** succeeded,
* the artifacts appear on [Maven Central](https://central.sonatype.com/search?q=no.nordicsemi.android)
  within a few minutes to an hour,
* edit the release notes of the GitHub release, if needed.

## Release types

| Release type | Version | Test | Docs | Publish (Maven Central) | Deploy (Google Play) | GitHub release |
|---|---|---|---|---|---|---|
| **library and app** (default) | `3.4.0` | yes | yes | yes | yes | latest |
| **library only** | `3.4.0` | yes | yes | yes | skipped | latest |
| **app only** | `3.4.0.1` | yes | skipped | skipped | yes | not marked as latest |

An **app only** release is made when the app has to be released again, e.g. after a change in the
analytics or a fix in the sample app, and the libraries have not changed. Its version has a 4th number:
the first three are the version of the libraries that was released last, e.g. `3.4.0.1` is the first
app only release after the libraries `3.4.0`, `3.4.0.2` the second. The workflow checks that the tag
`3.4.0` exists, so a version with a suffix, e.g. `3.5.0-beta03`, can't be the base. The libraries, their
documentation and the tags of their versions are not touched, and the GitHub release is not marked as
the latest one, so `3.4.0` stays the latest release of the libraries. The unit tests are run as for
the other types.

The version name of the app is used by Firebase and Google Analytics, where the build number is not
shown. Do not release the app with a version name that was already released, e.g. from Android Studio
without a new tag. Use the workflow, so every release has its own tag and version name.

## Dry run

With **Dry run** ticked the workflow goes through all the stages, but nothing leaves the runner:

1. **Check** passes also for a version that was already released (it only warns that the tag exists).
2. **Test** runs the unit tests.
3. **Docs** (not for an **app only** release) generates the documentation, and prints the number of changed files. It does not commit
   or push them.
4. **Tag** creates the tag locally, on the runner, and does not push it.
5. **Publish** builds and signs the libraries into the local Maven repository of the runner
   (`./gradlew publishToMavenLocal`). This checks the signing key and the secrets, but does not
   upload anything.
   **Deploy** builds and signs the app bundle, and Google Play only validates it
   (`validate_only`), nothing is uploaded.
6. **GitHub release** does not create the release. It prints the notes it would have, in the summary
   of the run.

Use it to check a change of the release workflow, or the secrets, before a real release. The default
is not a dry run.

## How the version is set

The Nordic Gradle plugins use the version name from (in this order):

1. the `releaseVersion` Gradle property, e.g. `-PreleaseVersion=3.5.0-alpha01`,
2. the `RELEASE_VERSION` environment variable,
3. the latest git tag,
4. `0.0.0` if none of the above is available.

The **Release** workflow sets `RELEASE_VERSION`, so the version does not depend on the tags. The
version code of the app is based on the number of commits, so **Deploy** checks out the whole history.

## Fastlane

The GitHub runners do not have Fastlane installed. **Deploy** installs it with `ruby/setup-ruby`
from `Gemfile` and `Gemfile.lock`, and runs it with `bundle exec`. To update Fastlane, run
`bundle update fastlane` and commit the `Gemfile.lock`.

## Troubleshooting

* **A stage failed.** Open the run, fix the cause (e.g. a failing test needs a pull request first),
  and use **Re-run failed jobs**. The stages that succeeded are not repeated: the tag of the version,
  and the documentation commit, stay. Only the failed stage and the following ones run.
  If the cause needs a change in the code, it is simpler to delete the tag and the documentation
  commit, if they were created, and run the workflow again.
* **Check: the tag already exists.** The version was released, or a previous run failed after it
  created the tag. Delete the tag if nothing was published (`git push origin :refs/tags/<version>`),
  or use a new version.
* **Docs: the push was rejected.** The branch changed during the release, or it is protected and
  does not allow pushes from GitHub Actions. Run the workflow again.
* **Check: the library version was not released.** An app only release, e.g. `3.4.0.1`, is based on a
  released version of the libraries, `3.4.0`, which must have a tag. Use a version that exists, or make a
  full release first.
* **Publish or Deploy failed.** Use **Re-run failed jobs**. The tag is built again. The other one of
  the two is not repeated if it succeeded.
