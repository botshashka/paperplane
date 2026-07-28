package dev.paperplane.cli.commands

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import dev.paperplane.cli.Versions
import dev.paperplane.cli.server.PaperVersionResolver
import dev.paperplane.cli.ui.Ansi
import dev.paperplane.cli.ui.EXIT_CANCELLED
import dev.paperplane.cli.ui.InteractivePrompts
import dev.paperplane.cli.ui.PromptCancelledException
import dev.paperplane.cli.ui.TerminalUI
import dev.paperplane.cli.util.JavaRuntimeUtil
import dev.paperplane.cli.util.Platform
import java.io.File
import java.io.IOException

/**
 * Everything `ppl create` reaches outside itself, in one place so tests can scaffold without
 * touching the network.
 *
 * The two catalogue lookups are *factories* rather than instances on purpose: both memoize, and a
 * long-lived CLI object handing out a resolver from a previous invocation would serve a stale
 * version list.
 */
class CreateEnvironment(
    val newResolver: () -> PaperVersionResolver = { PaperVersionResolver() },
    val newMockBukkitCatalog: () -> MockBukkitCatalog = { MockBukkitCatalog() },
    /** The local JVM's feature release, or null when it cannot be read. */
    val hostJavaMajor: () -> Int? = { JavaRuntimeUtil.majorVersion("java") },
    /**
     * What a relative project name is resolved against. The working directory in production, and
     * the one seam a test has: the JDK caches the process CWD, so `File(slug)` cannot be redirected
     * by setting `user.dir` and the wizard would otherwise scaffold into the repo.
     */
    val workingDir: File = File("").absoluteFile,
)

open class CreateCommand(
    private val ui: TerminalUI,
    private val prompts: InteractivePrompts,
    private val env: CreateEnvironment = CreateEnvironment(),
) : CliktCommand(name = "create") {
  companion object {
    private const val WRAPPER_TIMEOUT_SECONDS = 60L
    private const val PAPER_VERSIONS_TO_SHOW = 5

    /**
     * What a Paper version may look like. Deliberately permissive about *which* versions exist —
     * that is Fill's job, and it must stay answerable offline — but strict about the character set,
     * because the string is interpolated into a URL and into a Gradle coordinate.
     */
    private val VERSION_SHAPE = Regex("""[0-9][0-9.\-]*""")

    private val CREATING_MESSAGES =
        listOf(
            "Folding your plugin...",
            "Smoothing things out...",
            "Shaping things up...",
            "Putting it together...",
        )

    private val SUCCESS_MESSAGES =
        listOf(
            "Your plugin is ready!",
            "All set!",
            "Good to go!",
            "All yours!",
        )
  }

  private data class ProjectConfig(
      val projectDir: File,
      val projectName: String,
      val displayName: String,
      val className: String,
      val packageName: String,
      val author: String,
      val paperVersion: String,
      val useKotlin: Boolean,
      val devMode: DevMode,
      val jbr: String,
      /**
       * Paper's own Java floor for [paperVersion], from Fill when reachable so the scaffold tracks
       * Paper rather than a hardcoded table; see [ProjectTemplates.buildGradle].
       */
      val minimumJava: Int = Versions.minimumJava(paperVersion),
      /** Whether to add the foojay resolver so Gradle can fetch [minimumJava] itself. */
      val toolchainDownload: Boolean = false,
  )

  /**
   * Whether the local `java` is too old for [requiredJava], or null when it cannot be determined.
   *
   * A heuristic, deliberately: Gradle resolves toolchains from every JDK it can auto-detect, not
   * just the one on PATH, so a "too old" answer means "probably needs a download", not "certainly".
   * That is why the resolver is *offered* rather than imposed — and adding it costs nothing when
   * the JDK does turn out to be installed, since Gradle only downloads when no local match exists.
   */
  private fun localJavaBelow(requiredJava: Int): Boolean? =
      env.hostJavaMajor()?.let { it < requiredJava }

  /** Tracks a scaffold in progress so cancellation (prompt, shutdown) can roll it back. */
  private sealed class ScaffoldState {
    object None : ScaffoldState()

    data class InProgress(val dir: File, var wrapperProcess: Process? = null) : ScaffoldState()
  }

  @Volatile private var scaffoldState: ScaffoldState = ScaffoldState.None

  /** Idempotent rollback. Destroys the wrapper subprocess and deletes the scaffold directory. */
  private fun rollback() {
    val state = scaffoldState as? ScaffoldState.InProgress ?: return
    scaffoldState = ScaffoldState.None
    state.wrapperProcess?.destroyForcibly()
    try {
      if (state.dir.exists()) state.dir.deleteRecursively()
    } catch (_: IOException) {
      // best-effort
    }
  }

  private val name by argument(help = "Project directory name").optional()
  private val pluginName by option("--name", "-n", help = "Plugin display name").default("")
  private val paperVersion by option("--paper", help = "Paper MC version").default("")
  private val author by option("--author", "-a", help = "Plugin author").default("")
  private val useKotlin by option("--kotlin", "-k", help = "Use Kotlin instead of Java").flag()
  private val noToolchainDownload by
      option(
              "--no-toolchain-download",
              help = "Don't let Gradle download the JDK this Paper version needs",
          )
          .flag()

  override fun run() {
    prompts.beginInteractiveView()
    try {
      if (name == null) {
        runInteractive()
      } else {
        runNonInteractive()
      }
    } catch (_: PromptCancelledException) {
      rollback()
      ui.cancelled()
      throw ProgramResult(EXIT_CANCELLED)
    } finally {
      prompts.endInteractiveView()
      ui.endView()
    }
  }

  private fun deriveSlug(displayName: String): String =
      displayName.trim().lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')

  private fun slugWords(slug: String): List<String> =
      slug.split("-").filter { it.isNotEmpty() }.map { it.replaceFirstChar { c -> c.uppercase() } }

  private fun deriveClassName(slug: String): String = slugWords(slug).joinToString("")

  private fun deriveDisplayName(slug: String): String = slugWords(slug).joinToString(" ")

  private fun derivePackage(author: String, slug: String): String =
      "me.${author.lowercase().replace(Regex("[^a-z0-9]"), "")}.${slug.replace("-", "")}"

  private fun isValidPackage(pkg: String): Boolean {
    if (pkg.isEmpty()) return false
    val segments = pkg.split(".")
    return segments.all { seg ->
      seg.isNotEmpty() &&
          seg.first().isLetter() &&
          seg.all { it.isLetterOrDigit() || it == '_' } &&
          seg.first().isLowerCase()
    }
  }

  private fun deriveAuthor(): String = System.getProperty("user.name") ?: "author"

  /** A user-supplied path, honoured as given when absolute and rooted at the CWD when not. */
  private fun resolveProjectDir(path: String): File =
      File(path).let { if (it.isAbsolute) it else File(env.workingDir, path) }

  private fun promptProjectNameAndDir(): Triple<String, String, File> {
    while (true) {
      val displayName = prompts.prompt("Plugin name", "My Plugin")
      val slug = deriveSlug(displayName)
      if (slug.isEmpty()) {
        ui.block { error("Could not derive a project name from '$displayName'") }
        continue
      }
      val projectDir = resolveProjectDir(slug)
      if (projectDir.exists()) {
        ui.block { error("Directory '$slug' already exists") }
        continue
      }
      return Triple(displayName, slug, projectDir)
    }
  }

  private fun promptPackageName(resolvedAuthor: String, slug: String): String {
    while (true) {
      val pkg = prompts.prompt("Package", derivePackage(resolvedAuthor, slug))
      if (isValidPackage(pkg)) return pkg
      ui.block { error("Invalid package name (use lowercase segments like com.example.myplugin)") }
    }
  }

  /**
   * Returns an error message when [version] cannot be scaffolded, or null when it is fine.
   *
   * Catching a bad `--paper` here matters because the failure it prevents is remote from its cause:
   * an unknown version scaffolds cleanly and then dies inside Gradle with "Could not find
   * io.papermc.paper:paper-api:…", which reads as a broken template rather than a typo. A version
   * list we could not fetch abstains rather than blocks, so `--paper` still works offline.
   */
  internal fun validatePaperVersion(version: String, resolver: PaperVersionResolver): String? {
    // Shape first, because an unparseable version is not "could not check" — it is wrong, and the
    // abstain-when-offline rule below would otherwise wave it through to the network, where a
    // space or '%' in the derived MockBukkit artifact name makes URI.create throw.
    if (!VERSION_SHAPE.matches(version)) {
      return "Paper '$version' is not a version — expected digits and dots, like 1.21.11 or 26.2."
    }
    if (!Versions.isSupported(version)) {
      return "Paper $version is not supported — PaperPlane requires " +
          "Paper ${Versions.MIN_SUPPORTED_PAPER} or newer."
    }
    if (resolver.knows(version) != false) return null
    val suggestions = resolver.suggestions(PAPER_VERSIONS_TO_SHOW)
    return "Paper $version does not exist." +
        if (suggestions.isEmpty()) "" else " Recent versions: ${suggestions.joinToString(", ")}."
  }

  private fun runInteractive() {
    ui.header(Versions.paperplaneVersion())
    ui.subtitle("Let's make a new Paper plugin")

    val (displayName, slug, projectDir) = promptProjectNameAndDir()
    val resolvedAuthor = prompts.prompt("Author", deriveAuthor())
    val className = deriveClassName(slug)
    val resolvedPackage = promptPackageName(resolvedAuthor, slug)

    // Newest-first and pre-releases included, each labelled with its channel: targeting a beta is a
    // legitimate choice for a dev who wants to be ready before Paper's next release, but it has to
    // be a deliberate one. The default lands on the newest *stable* build.
    val choices =
        ui.spin("Resolving Paper versions...") {
          env.newResolver().resolveChoices(PAPER_VERSIONS_TO_SHOW)
        }
    // -1 when nothing in the list could be confirmed stable, and left as -1 on purpose: it matches
    // no index, so no pre-release gets labelled "(latest)" or silently pre-selected. Pressing Enter
    // must never scaffold a beta the picker just called a release.
    val newestStable = choices.indexOfFirst { it.stable }
    if (newestStable < 0) {
      ui.block {
        warning("No stable Paper release could be confirmed")
        status("Every option below is a pre-release or an unverified build.")
      }
    }
    val versionLabels = choices.mapIndexed { i, c -> c.label(isLatest = i == newestStable) }
    val versionIndex =
        prompts.select("Paper version", versionLabels, default = newestStable.coerceAtLeast(0))
    val chosen = choices[versionIndex]

    val langIndex = prompts.select("Language", listOf("Java", "Kotlin"))
    val isKotlin = langIndex == 1

    val modeIndex =
        prompts.select(
            "Dev mode",
            DevMode.entries.map { InteractivePrompts.SelectOption(it.display, it.description) },
            note = "change anytime in paperplane.yml",
        )
    val devMode = DevMode.entries[modeIndex]

    val jbr = if (devMode == DevMode.HOT_RELOAD) resolveJbrSetting() else "auto"
    val toolchainDownload = resolveToolchainDownload(chosen.version, chosen.minimumJava)

    createProject(
        ProjectConfig(
            projectDir = projectDir,
            projectName = slug,
            displayName = displayName,
            className = className,
            packageName = resolvedPackage,
            author = resolvedAuthor,
            paperVersion = chosen.version,
            useKotlin = isKotlin,
            devMode = devMode,
            jbr = jbr,
            minimumJava = chosen.minimumJava,
            toolchainDownload = toolchainDownload,
        )
    )
  }

  /**
   * Warns when the local JDK is older than the chosen Paper needs, and offers to let Gradle fetch
   * the right one.
   *
   * Without this the mismatch surfaces on the first `ppl dev` as Gradle's "No matching toolchains
   * found for requested specification: {languageVersion=25}" — a failure remote from its cause, in
   * a project `ppl create` just reported as ready.
   *
   * `--no-toolchain-download` short-circuits the offer: a flag the user typed already answers the
   * question, and prompting anyway (with `default = true`) would write the resolver they opted out
   * of the moment they pressed Enter.
   */
  private fun resolveToolchainDownload(paperVersion: String, requiredJava: Int): Boolean {
    if (noToolchainDownload) return false
    val localJava = env.hostJavaMajor()
    if (localJava == null || localJava >= requiredJava) return false
    ui.block {
      error("Paper $paperVersion needs Java $requiredJava, but your `java` is Java $localJava.")
      status("Gradle can download JDK $requiredJava for this project on its first build.")
    }
    return prompts.confirm("Let Gradle download JDK $requiredJava?", default = true)
  }

  /**
   * Reports [message] and exits non-zero. A refusal must not exit 0: a shell driving `ppl create`
   * under `set -e` would otherwise carry on and fail later on a directory that was never created.
   */
  private fun abort(message: String): Nothing {
    ui.block { error(message) }
    throw ProgramResult(1)
  }

  private fun runNonInteractive() {
    // The positional argument may be a simple slug ("my-plugin") or a path ("./foo/my-plugin",
    // "/abs/path/my-plugin"). Split the two: the File honors the user's intent for where the
    // project lives; the slug is derived from the basename and drives rootProject.name, the class
    // name, and the package — all of which must be simple identifiers, never paths.
    val raw = name!!
    val projectDir = resolveProjectDir(raw)
    val slug = deriveSlug(projectDir.name)

    ui.header(Versions.paperplaneVersion())

    if (slug.isEmpty()) abort("Could not derive a project name from '$raw'")
    if (projectDir.exists()) abort("Directory '${projectDir.path}' already exists")

    val displayName = pluginName.ifEmpty { deriveDisplayName(slug) }
    val className = deriveClassName(slug)
    val resolvedAuthor = author.ifEmpty { deriveAuthor() }
    val resolvedPackage = derivePackage(resolvedAuthor, slug)

    val resolver = env.newResolver()
    val resolvedPaperVersion =
        if (paperVersion.isEmpty()) {
          ui.spin("Resolving latest Paper version...") { resolver.resolveLatest() }
        } else paperVersion
    validatePaperVersion(resolvedPaperVersion, resolver)?.let { abort(it) }

    val requiredJava = resolver.minimumJava(resolvedPaperVersion)
    // Nobody to ask here, so warn and enable rather than scaffolding a project that cannot build.
    // `--no-toolchain-download` is the opt-out for anyone who provisions JDKs themselves.
    val needsToolchain = localJavaBelow(requiredJava) == true && !noToolchainDownload
    if (needsToolchain) {
      ui.block {
        status(
            "Paper $resolvedPaperVersion needs Java $requiredJava — adding Gradle's toolchain " +
                "resolver so it can download one (--no-toolchain-download to skip)."
        )
      }
    }

    createProject(
        ProjectConfig(
            projectDir = projectDir,
            projectName = slug,
            displayName = displayName,
            className = className,
            packageName = resolvedPackage,
            author = resolvedAuthor,
            paperVersion = resolvedPaperVersion,
            useKotlin = useKotlin,
            devMode = DevMode.HOT_RELOAD,
            jbr = "auto",
            minimumJava = requiredJava,
            toolchainDownload = needsToolchain,
        )
    )
  }

  private fun resolveJbrSetting(): String {
    if (JavaRuntimeUtil.checkIsJbr("java")) {
      ui.block { success("JetBrains Runtime detected") }
      return "auto"
    }

    val jbrCache = File(Platform.paperplaneHome, "jbr")
    if (jbrCache.exists() && jbrCache.listFiles()?.isNotEmpty() == true) {
      ui.block { success("JetBrains Runtime found") }
      return "auto"
    }

    val choice =
        prompts.select(
            "JetBrains Runtime",
            listOf("Yes, use JBR", "No thanks"),
            note = "enables more reliable hot swapping (~200 MB download)",
        )
    return if (choice == 0) "on" else "off"
  }

  private fun createProject(config: ProjectConfig) {
    val wrapperOk = ui.spin(CREATING_MESSAGES.random()) { scaffoldFiles(config) }

    ui.block {
      success("${SUCCESS_MESSAGES.random()} — ${config.projectName}/")
      if (!wrapperOk) {
        error("Gradle wrapper failed — run 'gradle wrapper' manually")
      }
    }

    ui.block {
      info("cd", "${config.projectName}  ${Ansi.dim("switch to your project folder")}")
      info("ppl", "dev  ${Ansi.dim("launch the dev server")}")
    }
  }

  private fun scaffoldFiles(c: ProjectConfig): Boolean {
    // Only track for rollback if we're the ones who created the directory — never wipe a
    // pre-existing one.
    val createdByUs = !c.projectDir.exists()
    if (!createdByUs) return doScaffold(c)

    scaffoldState = ScaffoldState.InProgress(c.projectDir)
    val hook = Thread({ rollback() }, "create-scaffold-rollback")
    Runtime.getRuntime().addShutdownHook(hook)
    var completed = false
    try {
      return doScaffold(c).also { completed = true }
    } finally {
      if (!completed) rollback()
      scaffoldState = ScaffoldState.None
      try {
        Runtime.getRuntime().removeShutdownHook(hook)
      } catch (_: IllegalStateException) {
        // JVM already shutting down — hook will run on its own.
      }
    }
  }

  private fun doScaffold(c: ProjectConfig): Boolean {
    // writeTemplate creates parent directories for each file, so only the standalone .paperplane
    // directory (which has no files written into it here) needs an explicit mkdirs.
    File(c.projectDir, ".paperplane").mkdirs()
    // One lookup, shared by the build file and the test source. They have to agree: a coordinate
    // with no test that uses it is merely untidy, but a test that imports MockBukkit with no
    // coordinate behind it fails to compile. Resolved here rather than at prompt time so the
    // network call sits behind the scaffold spinner.
    val mockbukkit = env.newMockBukkitCatalog().resolve(c.paperVersion)
    writeBuildFiles(c, mockbukkit)
    writeSourceFiles(c, mockbukkit)
    writeConfigFiles(c)
    return runGradleWrapper(c.projectDir)
  }

  private fun writeBuildFiles(c: ProjectConfig, mockbukkit: MockBukkitDependency?) {
    ProjectTemplates.writeTemplate(
        c.projectDir,
        "build.gradle.kts",
        ProjectTemplates.buildGradle(
            className = c.className,
            packageName = c.packageName,
            author = c.author,
            paperVersion = c.paperVersion,
            isKotlin = c.useKotlin,
            javaRelease = c.minimumJava,
            mockbukkit = mockbukkit,
        ),
    )
    ProjectTemplates.writeTemplate(
        c.projectDir,
        "settings.gradle.kts",
        ProjectTemplates.settingsGradle(c.projectName, toolchainDownload = c.toolchainDownload),
    )
  }

  private fun writeSourceFiles(c: ProjectConfig, mockbukkit: MockBukkitDependency?) {
    val packagePath = c.packageName.replace(".", "/")
    val srcMain = if (c.useKotlin) "src/main/kotlin/$packagePath" else "src/main/java/$packagePath"
    val srcTest = if (c.useKotlin) "src/test/kotlin/$packagePath" else "src/test/java/$packagePath"
    if (c.useKotlin) {
      ProjectTemplates.writeTemplate(
          c.projectDir,
          "$srcMain/${c.className}.kt",
          ProjectTemplates.mainPluginKt(c.packageName, c.className, c.displayName),
      )
      ProjectTemplates.writeTemplate(
          c.projectDir,
          "$srcTest/${c.className}Test.kt",
          ProjectTemplates.testPluginKt(c.packageName, c.className, c.paperVersion, mockbukkit),
      )
    } else {
      ProjectTemplates.writeTemplate(
          c.projectDir,
          "$srcMain/${c.className}.java",
          ProjectTemplates.mainPluginJava(c.packageName, c.className, c.displayName),
      )
      ProjectTemplates.writeTemplate(
          c.projectDir,
          "$srcTest/${c.className}Test.java",
          ProjectTemplates.testPluginJava(c.packageName, c.className, c.paperVersion, mockbukkit),
      )
    }
  }

  private fun writeConfigFiles(c: ProjectConfig) {
    ProjectTemplates.writeTemplate(
        c.projectDir,
        "src/main/resources/config.yml",
        "# ${c.displayName} configuration\n",
    )
    ProjectTemplates.writeTemplate(
        c.projectDir,
        "paperplane.yml",
        ProjectTemplates.paperplaneYml(c.paperVersion, c.devMode.value, c.jbr),
    )
    ProjectTemplates.writeTemplate(c.projectDir, ".gitignore", ProjectTemplates.gitignore())
    ProjectTemplates.writeTemplate(
        c.projectDir,
        "README.md",
        ProjectTemplates.readme(c.displayName),
    )
    ProjectTemplates.writeTemplate(
        c.projectDir,
        ".vscode/extensions.json",
        ProjectTemplates.vscodeExtensions(),
    )
    ProjectTemplates.writeTemplate(
        c.projectDir,
        ".vscode/settings.json",
        ProjectTemplates.vscodeSettings(),
    )
  }

  /** Tests override to skip the real gradle subprocess and return a scripted result. */
  protected open fun runGradleWrapper(projectDir: File): Boolean {
    val wp =
        ProcessBuilder("gradle", "wrapper", "--gradle-version", Versions.GRADLE_WRAPPER)
            .directory(projectDir)
            .redirectErrorStream(true)
            .start()
    (scaffoldState as? ScaffoldState.InProgress)?.wrapperProcess = wp
    val finished = wp.waitFor(WRAPPER_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
    return if (!finished) {
      wp.destroyForcibly()
      false
    } else {
      wp.exitValue() == 0
    }
  }
}
