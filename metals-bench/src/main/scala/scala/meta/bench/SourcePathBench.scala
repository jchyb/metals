package scala.meta.bench

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Optional
import java.util.concurrent.TimeUnit

import scala.concurrent.ExecutionContextExecutor

import scala.meta.internal.metals
import scala.meta.internal.metals.Embedded
import scala.meta.internal.metals.MetalsEnrichments._
import scala.meta.internal.metals.MtagsBinaries
import scala.meta.internal.metals.MtagsResolver
import scala.meta.internal.metals.clients.language.NoopLanguageClient
import scala.meta.internal.pc.PresentationCompilerConfigImpl
import scala.meta.internal.pc.ScalaPresentationCompiler
import scala.meta.io.AbsolutePath
import scala.meta.pc.HoverSignature
import scala.meta.pc.PresentationCompiler
import scala.meta.pc.SourcePathMode

import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Level
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.TearDown

/**
 * The first request of a new presentation compiler on a generated source path
 * (see [[SyntheticSourcePath]]) with no class files.
 *
 * Every invocation creates a fresh presentation compiler, so that it measures
 * loading the source path from scratch. Use `-prof gc` for allocation.
 *
 * {{{
 * bench/Jmh/run -i 5 -wi 2 -f1 -prof gc .*SourcePathBench -p scalaVersion=3.10.1,2.13.18
 * }}}
 */
@State(Scope.Benchmark)
class SourcePathBench {

  @Param(Array("1000"))
  var files: Int = _

  @Param(Array("0", "10"))
  var inferredPercent: Int = _

  /** `FULL` or `PRUNED`, the modes that load the source path given to the compiler. */
  @Param(Array("FULL", "PRUNED"))
  var sourcePathMode: String = _

  @Param(Array("3.10.1"))
  var scalaVersion: String = _

  private implicit val ec: ExecutionContextExecutor =
    scala.concurrent.ExecutionContext.global
  private val tmp: Path = Files.createTempDirectory("metals-sourcepath")
  private val embedded = new Embedded(
    AbsolutePath(tmp),
    new metals.WorkDoneProgress(NoopLanguageClient, metals.Time.system),
  )

  private var generated: SyntheticSourcePath.Generated = _
  private var request: SourceRequest = _
  private var newCompiler: () => PresentationCompiler = _
  private var classpath: List[Path] = Nil
  private var pc: PresentationCompiler = _

  @Setup(Level.Trial)
  def setupTrial(): Unit = {
    generated = SyntheticSourcePath.generate(tmp, files, inferredPercent)
    request = SourceRequest.fromPath(
      generated.mainFile.toString,
      generated.mainText,
      "c.wo@@rk",
    )
    val (create, cp) = SourcePathBench.compiler(scalaVersion, embedded)
    newCompiler = create
    classpath = cp
  }

  @Setup(Level.Invocation)
  def setupInvocation(): Unit = {
    pc = SourcePathBench.newInstance(
      newCompiler,
      classpath,
      sourcePathMode,
      generated.sourceDir,
    )
  }

  @TearDown(Level.Invocation)
  def tearDownInvocation(): Unit = pc.shutdown()

  @TearDown(Level.Trial)
  def tearDownTrial(): Unit = AbsolutePath(tmp).deleteRecursively()

  @Benchmark
  @BenchmarkMode(Array(Mode.SingleShotTime))
  @OutputTimeUnit(TimeUnit.MILLISECONDS)
  def firstHover(): Optional[HoverSignature] = {
    val hover = request.hover(pc)
    if (!hover.isPresent())
      throw new IllegalStateException("Expected a hover on `c.work`")
    hover
  }
}

object SourcePathBench {

  /** Creates presentation compilers for `scalaVersion`, with the classpath they need. */
  def compiler(scalaVersion: String, embedded: Embedded)(implicit
      ec: ExecutionContextExecutor
  ): (() => PresentationCompiler, List[Path]) =
    MtagsResolver.default().resolve(scalaVersion) match {
      case Some(MtagsBinaries.BuildIn) =>
        val classpath = List(
          Paths.get(
            classOf[
              Option[_]
            ].getProtectionDomain.getCodeSource.getLocation.toURI
          )
        )
        (() => new ScalaPresentationCompiler(), classpath)
      case Some(artifacts: MtagsBinaries.Artifacts)
          if artifacts.isScala3PresentationCompiler =>
        val classpath = artifacts.jars.filter { jar =>
          val name = jar.getFileName.toString
          name.startsWith("scala-library") || name.startsWith("scala3-library")
        }
        (() => embedded.presentationCompiler(artifacts), classpath)
      case other =>
        throw new IllegalArgumentException(
          s"No built-in or Scala 3 presentation compiler for $scalaVersion: $other"
        )
    }

  def newInstance(
      newCompiler: () => PresentationCompiler,
      classpath: List[Path],
      sourcePathMode: String,
      sourceDir: Path,
  ): PresentationCompiler =
    newCompiler()
      .withConfiguration(
        PresentationCompilerConfigImpl(
          sourcePathMode = SourcePathMode.valueOf(sourcePathMode),
          timeoutDelay = 10,
          timeoutUnit = TimeUnit.MINUTES,
        )
      )
      .newInstance(
        "sourcepath-bench",
        classpath.asJava,
        Nil.asJava,
        () => List(sourceDir).asJava,
      )
}

/**
 * Later requests of a long-lived presentation compiler on a generated source path
 * (see [[SyntheticSourcePath]]).
 *
 * Each invocation is a new run hovering `work` of a different generated class, in
 * turn, so it first loads (or completes) what earlier requests did not need. After
 * the warmup, every class has been requested at least once, so this measures the
 * steady state of a compiler that keeps the source path across requests.
 *
 * {{{
 * bench/Jmh/run -i 5 -wi 3 -w 3s -r 2s -f1 -prof gc .*SourcePathLaterBench -p scalaVersion=3.10.1,2.13.18
 * }}}
 */
@State(Scope.Benchmark)
class SourcePathLaterBench {

  @Param(Array("1000"))
  var files: Int = _

  @Param(Array("0", "10"))
  var inferredPercent: Int = _

  /** `FULL` or `PRUNED`, the modes that load the source path given to the compiler. */
  @Param(Array("FULL", "PRUNED"))
  var sourcePathMode: String = _

  @Param(Array("3.10.1"))
  var scalaVersion: String = _

  private implicit val ec: ExecutionContextExecutor =
    scala.concurrent.ExecutionContext.global
  private val tmp: Path = Files.createTempDirectory("metals-sourcepath")
  private val embedded = new Embedded(
    AbsolutePath(tmp),
    new metals.WorkDoneProgress(NoopLanguageClient, metals.Time.system),
  )

  private var generated: SyntheticSourcePath.Generated = _
  private var pc: PresentationCompiler = _
  private var requests = 0

  @Setup(Level.Trial)
  def setupTrial(): Unit = {
    generated = SyntheticSourcePath.generate(tmp, files, inferredPercent)
    val (newCompiler, classpath) =
      SourcePathBench.compiler(scalaVersion, embedded)
    pc = SourcePathBench.newInstance(
      newCompiler,
      classpath,
      sourcePathMode,
      generated.sourceDir,
    )
    laterHover()
  }

  @TearDown(Level.Trial)
  def tearDownTrial(): Unit = {
    pc.shutdown()
    AbsolutePath(tmp).deleteRecursively()
  }

  @Benchmark
  @BenchmarkMode(Array(Mode.AverageTime))
  @OutputTimeUnit(TimeUnit.MILLISECONDS)
  def laterHover(): Optional[HoverSignature] = {
    val cls = SyntheticSourcePath.className(requests % files)
    requests += 1
    val text =
      s"""|package app
          |
          |object Main {
          |  def run(c: $cls): Int = c.work
          |}
          |""".stripMargin
    val hover = SourceRequest
      .fromPath(generated.mainFile.toString, text, "c.wo@@rk")
      .hover(pc)
    if (!hover.isPresent())
      throw new IllegalStateException(s"Expected a hover on `$cls.work`")
    hover
  }
}
