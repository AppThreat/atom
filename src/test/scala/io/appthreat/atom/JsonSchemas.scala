package io.appthreat.atom

import com.networknt.schema.{Error, InputFormat, SchemaRegistry, SpecificationVersion}

import java.io.InputStream
import scala.jdk.CollectionConverters.*

/** Validates JSON text against a draft 4 schema, as the tests of the output formats do. */
object JsonSchemas:

  /** What a JSON document does wrong under the schema; empty for a valid one. */
  def draft4(schema: InputStream): String => List[Error] =
    val parsed =
        try
            SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_4).getSchema(schema)
        finally schema.close()
    json => parsed.validate(json, InputFormat.JSON).asScala.toList
