package io.appthreat.atom

import io.circe.syntax.EncoderOps
import io.circe.{Decoder, Encoder, HCursor, Json}
import io.shiftleft.codepropertygraph.generated.{Cpg, Languages}
import io.shiftleft.semanticcpg.language.{
    toMetaDataTraversalExtGen,
    toNodeTypeStarters,
    toTraversalSugarExt
}

package object parsedeps:

  def parseDependencies(cpg: Cpg): Either[String, DependencySlice] =
      cpg.metaData.language.map(_.toUpperCase).headOption match
        case Some(language)
            if Set(Languages.PYTHONSRC, Languages.PYTHON, "PY").contains(language) =>
            Right(PythonDependencyParser.parse(cpg))
        case Some(language) =>
            Left(s"'$language' is not yet supported for the `parsedeps` command")
        case _ => Left("Unable to extract atom language")

  trait XDependencyParser:
    def parse(cpg: Cpg): DependencySlice

  implicit val dependencySliceEncoder: Decoder[DependencySlice] =
      (c: HCursor) =>
          for
            modules       <- c.downField("modules").as[List[ModuleWithVersion]]
            pythonVersion <- c.downField("pythonVersion").as[Option[String]]
          yield DependencySlice(modules, pythonVersion)
  implicit val dependencySliceDecoder: Encoder[DependencySlice] =
      Encoder.instance { case DependencySlice(modules, pythonVersion) =>
          Json.fromFields(
            Seq("modules" -> modules.asJson) ++ pythonVersion.map(v => "pythonVersion" -> v.asJson)
          )
      }

  trait AtomSlice:
    def toJson: String

  implicit val moduleWithVersionEncoder: Encoder[ModuleWithVersion] =
      Encoder.forProduct4("name", "version", "versionSpecifiers", "importedSymbols")(x =>
          (x.name, x.version, x.versionSpecifiers, x.importedSymbols)
      )
  implicit val moduleWithVersionDecoder: Decoder[ModuleWithVersion] =
      Decoder.forProduct4("name", "version", "versionSpecifiers", "importedSymbols")(
        ModuleWithVersion.apply
      )

  /** `pythonVersion` is the runtime the project declares; the field is left out when nothing does.
    */
  case class DependencySlice(modules: Seq[ModuleWithVersion], pythonVersion: Option[String] = None)
      extends AtomSlice:
    override def toJson: String = this.asJson.noSpaces

  /** Whether one clause of a PEP 440 specifier set pins a single exact version, such as `==2.0` or
    * ` ==2.0` after a comma. Arbitrary equality (`===`), prefix matches (`==1.*`) and clauses
    * followed by an environment marker are not exact pins.
    */
  def isExactPin(clause: String): Boolean =
    val c = clause.trim
    c.startsWith("==") && !c.startsWith("===") && !c.contains('*') && !c.contains(';') &&
    c.stripPrefix("==").trim.nonEmpty

  case class ModuleWithVersion(
    name: String,
    version: String = "",
    versionSpecifiers: String = "",
    importedSymbols: String = ""
  ):

    def merge(x: ModuleWithVersion): ModuleWithVersion =
      val vs = this.versions ++ x.versions
      val is = Seq(this.importedSymbols, x.importedSymbols).filter(_.nonEmpty).mkString(",")
      vs.find(isExactPin) match
        case Some(exactVersion) =>
            ModuleWithVersion(
              name,
              exactVersion.trim.stripPrefix("==").trim,
              vs.diff(Set(exactVersion)).mkString(","),
              importedSymbols = is
            )
        case None => ModuleWithVersion(
              name,
              versionSpecifiers = vs.mkString(","),
              importedSymbols = is
            )

    def versions: Set[String] =
        (if !version.isBlank then Set(s"==$version") else Set.empty) ++ versionSpecifiers.split(
          ','
        ).filterNot(_.isBlank)
  end ModuleWithVersion
end parsedeps
