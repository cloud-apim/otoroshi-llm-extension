package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.assistant.logic.Catalog
import com.cloud.apim.otoroshi.extensions.aigateway.entities.{McpConnector, McpConnectorTransport, McpConnectorTransportKind, McpSupport}
import com.cloud.apim.otoroshi.extensions.aigateway.mcp.{OpenApiMcpClient, OpenApiSchema}
import play.api.libs.json.*

import scala.concurrent.ExecutionContext
import scala.jdk.CollectionConverters.*

/**
 * Pure unit tests (no Otoroshi server) for the OpenAPI MCP connector building blocks:
 *  - the JSON-Schema -> langchain4j JsonSchemaElement converter (round-tripped via McpSupport.schemaToJson)
 *  - the reuse of Catalog.parse on a generic spec
 *  - the tool-name slugification
 */
class OpenApiMcpClientSuite extends munit.FunSuite {

  private val petSpec: JsObject = Json.obj(
    "openapi" -> "3.0.0",
    "info" -> Json.obj("title" -> "Petstore", "version" -> "1.0.0"),
    "servers" -> Json.arr(Json.obj("url" -> "https://api.example.com")),
    "paths" -> Json.obj(
      "/pets/{petId}" -> Json.obj(
        "get" -> Json.obj(
          "operationId" -> "getPetById",
          "summary" -> "Get a pet by id",
          "tags" -> Json.arr("pets"),
          "parameters" -> Json.arr(
            Json.obj("name" -> "petId", "in" -> "path", "required" -> true, "schema" -> Json.obj("type" -> "string"))
          )
        )
      ),
      "/pets" -> Json.obj(
        "post" -> Json.obj(
          "operationId" -> "createPet",
          "summary" -> "Create a pet",
          "tags" -> Json.arr("pets", "admin"),
          "requestBody" -> Json.obj(
            "required" -> true,
            "content" -> Json.obj("application/json" -> Json.obj("schema" -> Json.obj("$ref" -> "#/components/schemas/Pet")))
          )
        )
      )
    ),
    "components" -> Json.obj(
      "schemas" -> Json.obj(
        "Pet" -> Json.obj(
          "type" -> "object",
          "required" -> Json.arr("id", "name"),
          "properties" -> Json.obj(
            "id" -> Json.obj("type" -> "integer"),
            "name" -> Json.obj("type" -> "string"),
            "status" -> Json.obj("type" -> "string", "enum" -> Json.arr("available", "pending", "sold")),
            "tags" -> Json.obj("type" -> "array", "items" -> Json.obj("type" -> "string"))
          )
        )
      )
    )
  )

  private lazy val doc: Catalog.Document = Catalog.parse(petSpec, dropBulk = false)

  test("Catalog.parse reads a generic OpenAPI spec") {
    assertEquals(doc.operations.size, 2)
    val ids = doc.operations.map(_.operationId).toSet
    assert(ids.contains("getPetById"), "should expose getPetById")
    assert(ids.contains("createPet"), "should expose createPet")
    val get = doc.byOperationId("getPetById")
    assertEquals(get.method, "get")
    assertEquals(get.path, "/pets/{petId}")
    assertEquals(get.parameters.head.in, "path")
    assert(get.parameters.head.required)
    assert(doc.byOperationId("createPet").requestBody.isDefined)
  }

  test("schema converter: primitives round-trip via schemaToJson") {
    val strBack = McpSupport.schemaToJson(OpenApiSchema.toJsonSchemaElement(Json.obj("type" -> "string", "description" -> "a name"), doc))
    assertEquals((strBack \ "type").as[String], "string")
    assertEquals((strBack \ "description").as[String], "a name")

    val intBack = McpSupport.schemaToJson(OpenApiSchema.toJsonSchemaElement(Json.obj("type" -> "integer"), doc))
    assertEquals((intBack \ "type").as[String], "integer")

    val boolBack = McpSupport.schemaToJson(OpenApiSchema.toJsonSchemaElement(Json.obj("type" -> "boolean"), doc))
    assertEquals((boolBack \ "type").as[String], "boolean")
  }

  test("schema converter: enum becomes a string schema with enum values") {
    val back = McpSupport.schemaToJson(OpenApiSchema.toJsonSchemaElement(
      Json.obj("type" -> "string", "enum" -> Json.arr("a", "b", "c")), doc))
    assertEquals((back \ "type").as[String], "string")
    assertEquals((back \ "enum").as[Seq[String]], Seq("a", "b", "c"))
  }

  test("schema converter: array of string") {
    val back = McpSupport.schemaToJson(OpenApiSchema.toJsonSchemaElement(
      Json.obj("type" -> "array", "items" -> Json.obj("type" -> "string")), doc))
    assertEquals((back \ "type").as[String], "array")
    assertEquals((back \ "items" \ "type").as[String], "string")
  }

  test("schema converter: $ref is resolved eagerly against the spec components") {
    val back = McpSupport.schemaToJson(OpenApiSchema.toJsonSchemaElement(
      Json.obj("$ref" -> "#/components/schemas/Pet"), doc))
    assertEquals((back \ "type").as[String], "object")
    assertEquals((back \ "properties" \ "id" \ "type").as[String], "integer")
    assertEquals((back \ "properties" \ "name" \ "type").as[String], "string")
    // nested enum + array survive the conversion
    assertEquals((back \ "properties" \ "status" \ "enum").as[Seq[String]], Seq("available", "pending", "sold"))
    assertEquals((back \ "properties" \ "tags" \ "type").as[String], "array")
    assertEquals((back \ "required").as[Seq[String]].toSet, Set("id", "name"))
  }

  private def schemasIn(schema: JsValue): Int = schema match {
    case o: JsObject => (if (o.value.contains("type") || o.value.contains("anyOf")) 1 else 0) + o.value.values.map(schemasIn).sum
    case a: JsArray => a.value.map(schemasIn).sum
    case _ => 0
  }

  // each schema names the next one several times: written in full, it doubles or more at each level
  private def linked(levels: Int, operations: Int): JsObject = Json.obj(
    "openapi" -> "3.0.0",
    "servers" -> Json.arr(Json.obj("url" -> "https://api.example.com")),
    "paths" -> JsObject((1 to operations).map(i => s"/things/$i" -> Json.obj("post" -> Json.obj(
      "operationId" -> s"thing$i",
      "parameters" -> Json.arr(Json.obj("name" -> "dry", "in" -> "query", "schema" -> Json.obj("type" -> "boolean"))),
      "requestBody" -> Json.obj("content" -> Json.obj("application/json" -> Json.obj("schema" -> Json.obj("$ref" -> "#/components/schemas/S0"))))
    )))),
    "components" -> Json.obj("schemas" -> JsObject((0 to levels).map { i =>
      val next = Json.obj("$ref" -> s"#/components/schemas/S${i + 1}")
      s"S$i" -> (if (i == levels) Json.obj("type" -> "string") else Json.obj(
        "type" -> "object",
        "required" -> Json.arr("name", "left"),
        "properties" -> Json.obj(
          "name" -> Json.obj("type" -> "string"),
          "left" -> next,
          "right" -> next,
          "all" -> Json.obj("type" -> "array", "items" -> next),
          "one" -> Json.obj("oneOf" -> Json.arr(next, next)),
          "size" -> Json.obj("type" -> "integer"),
        )
      ))
    }))
  )

  private def connector(id: String, options: JsObject): McpConnector =
    McpConnector(id = id, enabled = true, name = id, transport = McpConnectorTransport(McpConnectorTransportKind.Openapi, options))

  // the document is in the connector: nothing is called
  private def toolsOf(connector: McpConnector) = new OpenApiMcpClient(connector, null, ExecutionContext.global).listTools()

  test("schema converter: a nested schema is written whole") {
    val deep = (1 to 12).foldLeft(Json.obj("type" -> "string"))((inner, i) => Json.obj("type" -> "object", "properties" -> Json.obj(s"level$i" -> inner)))
    val bounded = OpenApiSchema.bounded()(budget => OpenApiSchema.toJsonSchemaElement(deep, doc, budget = budget).asInstanceOf[dev.langchain4j.model.chat.request.json.JsonObjectSchema])
    assert(!bounded.cut)
    val path = (1 to 12).reverse.map(i => s"properties.level$i").mkString(".")
    assertEquals(path.split("\\.").foldLeft[JsValue](McpSupport.schemaToJson(bounded.parameters))((o, k) => (o \ k).as[JsValue]).as[JsObject].value("type"), JsString("string"))
  }

  test("a tool keeps the top of its schemas when they do not fit") {
    val tools = toolsOf(connector("linked", Json.obj("spec" -> linked(levels = 40, operations = 1)))).asScala.toSeq
    assertEquals(tools.map(_.name()), Seq("thing1"))
    val json = McpSupport.schemaToJson(tools.head.parameters())
    assert(schemasIn(json) <= OpenApiSchema.maxNodes, schemasIn(json).toString)
    assertEquals((json \ "properties" \ "dry" \ "type").as[String], "boolean")
    val body = (json \ "properties" \ "body").as[JsObject]
    assertEquals((body \ "required").as[Seq[String]], Seq("name", "left"))
    // the same thing on both sides, not one side whole and the other one missing
    Seq("left", "right").foreach { side =>
      val inner = (body \ "properties" \ side).as[JsObject]
      assertEquals((inner \ "properties").as[JsObject].keys.toSet, Set("name", "left", "right", "all", "one", "size"), side)
      assertEquals((inner \ "properties" \ "size" \ "type").as[String], "integer", side)
    }
    // where it stops, anything is accepted
    def stops(schema: JsValue): Boolean = schema match {
      case o: JsObject => (o \ "additionalProperties").asOpt[Boolean].contains(true) || o.value.values.exists(stops)
      case a: JsArray => a.value.exists(stops)
      case _ => false
    }
    assert(stops(body))
  }

  test("the tools of a document fit together") {
    val tools = toolsOf(connector("many", Json.obj("spec" -> linked(levels = 40, operations = 3000)))).asScala.toSeq
    assertEquals(tools.size, 3000)
    val total = tools.map(t => schemasIn(McpSupport.schemaToJson(t.parameters())).toLong).sum
    assert(total <= 2L * OpenApiMcpClient.maxNodesPerDocument, total.toString)
  }

  test("schemas with many values, parts or properties are counted too") {
    def tool(schema: JsObject) = {
      val spec = linked(1, 1).deepMerge(Json.obj("components" -> Json.obj("schemas" -> Json.obj("S1" -> schema))))
      McpSupport.schemaToJson(toolsOf(connector("wide", Json.obj("spec" -> spec))).asScala.head.parameters())
    }
    val names = (1 to 200000).map(i => s"name-$i")
    Seq(
      Json.obj("type" -> "string", "enum" -> names),
      Json.obj("type" -> "string", "description" -> names.mkString(" ")),
      Json.obj("type" -> "object", "required" -> names, "properties" -> JsObject(names.map(n => n -> Json.obj("type" -> "string")))),
      Json.obj("allOf" -> JsArray(names.map(n => Json.obj("properties" -> Json.obj(n -> Json.obj("type" -> "string")))))),
      Json.obj("oneOf" -> JsArray(names.map(n => Json.obj("type" -> "string", "description" -> n)))),
      Json.obj("type" -> "object", "properties" -> JsObject(names.map(n => n -> Json.obj("$ref" -> "#/components/schemas/None")))),
    ).foreach { schema =>
      val json = tool(schema)
      assert(schemasIn(json) <= 2 * OpenApiSchema.maxNodes, s"${Json.stringify(schema).take(60)}: ${schemasIn(json)}")
      assertEquals((json \ "properties" \ "body" \ "properties" \ "name" \ "type").asOpt[String], Some("string"))
      // some of the variants, or of the values, would refuse the other ones
      assertEquals((json \ "properties" \ "body" \ "properties" \ "left" \ "anyOf").toOption, None)
      assertEquals((json \ "properties" \ "body" \ "properties" \ "left" \ "enum").toOption, None)
    }
  }

  test("the tools are made once for a document and its filters") {
    val one = connector("once", Json.obj("spec" -> petSpec))
    val tools = toolsOf(one)
    assertEquals(tools.asScala.map(_.name()).toSet, Set("getPetById", "createPet"))
    assert(toolsOf(one) eq tools)
    val filtered = connector("once", Json.obj("spec" -> petSpec, "include_tags" -> Json.arr("admin")))
    assertEquals(toolsOf(filtered).asScala.map(_.name()).toSeq, Seq("createPet"))
    assertEquals(toolsOf(one).asScala.map(_.name()).toSet, Set("getPetById", "createPet"))
    val changed = connector("once", Json.obj("spec" -> (petSpec ++ Json.obj("paths" -> Json.obj()))))
    assertEquals(toolsOf(changed).size(), 0)
  }

  test("a document larger than the limit is not read") {
    val spec = petSpec ++ Json.obj("info" -> Json.obj("title" -> "x" * OpenApiMcpClient.maxSpecSize))
    assertEquals(toolsOf(connector("huge", Json.obj("spec" -> spec))).size(), 0)
    assertEquals(toolsOf(connector("huge", Json.obj("spec" -> Json.stringify(spec)))).size(), 0)
  }

  test("tool name slugification keeps valid chars and dedups") {
    assertEquals(OpenApiMcpClient.slugifyName("getPetById"), "getPetById")
    assertEquals(OpenApiMcpClient.slugifyName("get pet/by id"), "get_pet_by_id")
    assertEquals(OpenApiMcpClient.slugifyName("  weird@@name!! "), "weird_name")
  }
}
