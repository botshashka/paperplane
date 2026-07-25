package dev.paperplane.cli.commands

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import dev.paperplane.cli.Versions
import dev.paperplane.cli.server.PaperVersionChoice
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

open class CreateCommand(
    private val ui: TerminalUI,
    private val prompts: InteractivePrompts,
    /**
     * Injectable so tests can scaffold without reaching the network. Constructed per call rather
     * than held, because the resolver memoizes and a long-lived CLI object should not serve a stale
     * version list.
     */
    private val newResolver: () -> PaperVersionResolver = { PaperVersionResolver() },
) : CliktCommand(name = "create") {
  companion object {
    private const val WRAPPER_TIMEOUT_SECONDS = 60L
    private const val PAPER_VERSIONS_TO_SHOW = 5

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
  )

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

  private fun promptProjectNameAndDir(): Triple<String, String, File> {
    while (true) {
      val displayName = prompts.prompt("Plugin name", "My Plugin")
      val slug = deriveSlug(displayName)
      if (slug.isEmpty()) {
        ui.block { error("Could not derive a project name from '$displayName'") }
        continue
      }
      val projectDir = File(slug)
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
    if (!Versions.isSupported(version)) {
      return "Paper $version is not supported — PaperPlane requires " +
          "Paper ${Versions.MIN_SUPPORTED_PAPER} or newer."
    }
    val known = resolver.allVersions()
    if (known.isEmpty() || version in known) return null
    val suggestions =
        known.filter { Versions.isSupported(it) && !it.contains("-") }.take(PAPER_VERSIONS_TO_SHOW)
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
              newResolver().resolveChoices(PAPER_VERSIONS_TO_SHOW)
            }
            // Offline: keep the wizard usable on the pinned fallback rather than dead-ending.
            .ifEmpty {
              listOf(
                  PaperVersionChoice(
                      version = Versions.PAPER_FALLBACK,
                      stable = true,
                      supported = true,
                      minimumJava = Versions.minimumJava(Versions.PAPER_FALLBACK),
                  )
              )
            }
    val newestStable = choices.indexOfFirst { it.stable }.takeIf { it >= 0 } ?: 0
    val versionLabels = choices.mapIndexed { i, c -> c.label(isLatest = i == newestStable) }
    val versionIndex = prompts.select("Paper version", versionLabels, default = newestStable)
    val resolvedPaperVersion = choices[versionIndex].version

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

    createProject(
        ProjectConfig(
            projectDir = projectDir,
            projectName = slug,
            displayName = displayName,
            className = className,
            packageName = resolvedPackage,
            author = resolvedAuthor,
            paperVersion = resolvedPaperVersion,
            useKotlin = isKotlin,
            devMode = devMode,
            jbr = jbr,
        )
    )
  }

  private fun runNonInteractive() {
    // The positional argument may be a simple slug ("my-plugin") or a path ("./foo/my-plugin",
    // "/abs/path/my-plugin"). Split the two: the File honors the user's intent for where the
    // project lives; the slug is derived from the basename and drives rootProject.name, the class
    // name, and the package — all of which must be simple identifiers, never paths.
    val raw = name!!
    val projectDir = File(raw)
    val slug = deriveSlug(projectDir.name)

    ui.header(Versions.paperplaneVersion())

    if (slug.isEmpty()) {
      ui.block { error("Could not derive a project name from '$raw'") }
      return
    }
    if (projectDir.exists()) {
      ui.block { error("Directory '${projectDir.path}' already exists") }
      return
    }

    val displayName = pluginName.ifEmpty { deriveDisplayName(slug) }
    val className = deriveClassName(slug)
    val resolvedAuthor = author.ifEmpty { deriveAuthor() }
    val resolvedPackage = derivePackage(resolvedAuthor, slug)

    val resolver = newResolver()
    val resolvedPaperVersion =
        if (paperVersion.isEmpty()) {
          ui.spin("Resolving latest Paper version...") { resolver.resolveLatest() }
        } else paperVersion
    validatePaperVersion(resolvedPaperVersion, resolver)?.let { message ->
      ui.block { error(message) }
      return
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
    writeBuildFiles(c)
    writeSourceFiles(c)
    writeConfigFiles(c)
    return runGradleWrapper(c.projectDir)
  }

  private fun writeBuildFiles(c: ProjectConfig) {
    ProjectTemplates.writeTemplate(
        c.projectDir,
        "build.gradle.kts",
        ProjectTemplates.buildGradle(
            c.className,
            c.packageName,
            c.author,
            c.paperVersion,
            c.useKotlin,
        ),
    )
    ProjectTemplates.writeTemplate(
        c.projectDir,
        "settings.gradle.kts",
        ProjectTemplates.settingsGradle(c.projectName),
    )
  }

  private fun writeSourceFiles(c: ProjectConfig) {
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
          ProjectTemplates.testPluginKt(c.packageName, c.className),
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
          ProjectTemplates.testPluginJava(c.packageName, c.className),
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
