// ktfmt formatting for a project's top-level Gradle scripts (`build.gradle.kts`, and at the root
// `settings.gradle.kts` too).
//
// ktfmt builds the source set for `ktfmtCheckScripts` / `ktfmtFormatScripts` as
//     fileTree(projectDir).filter { it.extension == "kts" }.filter { it.parentFile == projectDir }
// — two content predicates applied *after* an unpatterned, fully recursive walk. The set that comes
// out is right, but producing it enumerates every generated directory: in `cli` that walk visits
// 1505 entries, 1080 of them under `build/`. Anything that rewrites a build directory while the
// walk is in flight (`processTestResources` under `--rerun-tasks`) makes a file vanish mid-walk and
// the task dies with "Could not read path '…'".
//
// An include *pattern* expresses the same file set but prunes at the directory level instead of
// filtering after the fact, so `build/` is never entered: same one file in, zero directories
// walked. Keep this as a pattern — reverting to a post-walk `filter {}` reintroduces the race.
plugins {
  base
  id("com.ncorti.ktfmt.gradle")
}

// ktfmt resolves its own formatter jar from the project's repositories. Declared here rather than
// relying on paperplane.java, so this plugin also works on the root project, which has no other
// reason to define repositories.
repositories { mavenCentral() }

val topLevelGradleScripts = fileTree(projectDir) { include("*.kts") }

tasks
    .withType<SourceTask>()
    .matching { it.name == "ktfmtCheckScripts" || it.name == "ktfmtFormatScripts" }
    .configureEach { setSource(topLevelGradleScripts) }
