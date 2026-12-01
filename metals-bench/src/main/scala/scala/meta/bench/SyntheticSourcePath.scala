package scala.meta.bench

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

import scala.util.Random

/**
 * Generates a synthetic source path, which the presentation compiler has to
 * load from sources because there are no class files for it.
 *
 * The shape is chosen to separate the cost of completing signatures from the
 * cost of typechecking bodies:
 *  - signatures only refer to a small set of leaf classes (`gen.core.K*`),
 *  - bodies refer to `fanout` random other classes.
 * Typechecking the body of every loaded file therefore reaches (almost) the
 * whole source path, while completing only signatures stays local.
 *
 * `inferredPercent` of the classes also get a member without an explicit
 * result type whose body refers to another class. Inferring it requires
 * typechecking the body, like in real code bases.
 */
object SyntheticSourcePath {

  val coreSize = 10
  private val classesPerPackage = 50

  final case class Generated(sourceDir: Path, mainFile: Path, mainText: String)

  def className(i: Int): String = s"gen.p${i / classesPerPackage}.C$i"

  def generate(
      root: Path,
      files: Int,
      inferredPercent: Int,
      fanout: Int = 5,
      seed: Long = 42L,
  ): Generated = {
    val random = new Random(seed)
    val sourceDir = root.resolve("src")

    for (k <- 0 until coreSize) {
      write(
        sourceDir.resolve(s"gen/core/K$k.scala"),
        s"""|package gen.core
            |
            |class K$k {
            |  val id: Int = $k
            |}
            |""".stripMargin,
      )
    }

    def randomOther(i: Int): Int = {
      val j = random.nextInt(files - 1)
      if (j >= i) j + 1 else j
    }

    for (i <- 0 until files) {
      val refs = List.fill(fanout)(randomOther(i))
      val uses = refs.map(j => s"new ${className(j)}().value").mkString(" + ")
      val inferred =
        if (random.nextInt(100) < inferredPercent)
          s"\n  def derived = new ${className(randomOther(i))}().work\n"
        else ""
      write(
        sourceDir.resolve(s"gen/p${i / classesPerPackage}/C$i.scala"),
        s"""|package gen.p${i / classesPerPackage}
            |
            |class C$i {
            |  val value: Int = $i
            |  def core: gen.core.K${i % coreSize} = new gen.core.K${i % coreSize}()
            |  def work: Int = {
            |    val sum = $uses
            |    List(sum, value).map(_ + core.id).sum
            |  }
            |$inferred}
            |""".stripMargin,
      )
    }

    // The open file is not on the source path, like a file being edited.
    val mainFile = root.resolve("app/Main.scala")
    val mainText =
      s"""|package app
          |
          |object Main {
          |  def run(c: ${className(0)}): Int = c.work
          |}
          |""".stripMargin
    write(mainFile, mainText)
    Generated(sourceDir, mainFile, mainText)
  }

  private def write(path: Path, text: String): Unit = {
    Files.createDirectories(path.getParent)
    Files.write(path, text.getBytes(StandardCharsets.UTF_8))
  }
}
