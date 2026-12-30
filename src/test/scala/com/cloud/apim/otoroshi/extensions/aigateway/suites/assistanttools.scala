package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.assistant.AssistantConfiguration
import com.cloud.apim.otoroshi.extensions.aigateway.assistant.tools.ExecuteTool
import play.api.libs.json.Json

class AssistantToolsSuite extends munit.FunSuite {

  def config(write: Boolean, delete: Boolean): AssistantConfiguration = AssistantConfiguration.fromJson(Json.obj(
    "enabled" -> true, "allow_api_usage" -> true, "allow_api_write" -> write, "allow_api_delete" -> delete,
  ))

  val readOnly = config(write = false, delete = false)
  val noDelete = config(write = true, delete = false)
  val noWrite = config(write = false, delete = true)
  val everything = config(write = true, delete = true)

  def methodOf(method: String, config: AssistantConfiguration): Either[String, String] =
    ExecuteTool.methodOf(Json.obj("method" -> method), config)

  test("a method is the same whatever its case") {
    Seq("DELETE", "delete", "Delete", " dElEtE ").foreach { m =>
      assertEquals(methodOf(m, readOnly), Left("Delete not allowed"), m)
      assertEquals(methodOf(m, noDelete), Left("Delete not allowed"), m)
      assertEquals(methodOf(m, noWrite), Right("DELETE"), m)
    }
    Seq("POST", "post", "Put", "patch").foreach { m =>
      assertEquals(methodOf(m, readOnly), Left("Write not allowed"), m)
      assertEquals(methodOf(m, noWrite), Left("Write not allowed"), m)
      assertEquals(methodOf(m, noDelete), Right(m.toUpperCase), m)
    }
    Seq("GET", "get", "head", "Options").foreach(m => assertEquals(methodOf(m, readOnly), Right(m.toUpperCase), m))
  }

  test("a request without a method is a GET, an unknown method is refused") {
    assertEquals(ExecuteTool.methodOf(Json.obj(), readOnly), Right("GET"))
    assertEquals(methodOf("  ", readOnly), Right("GET"))
    Seq("TRACE", "CONNECT", "PURGE", "DELETE X").foreach(m => assertEquals(methodOf(m, everything), Left(s"unsupported method '$m'")))
  }
}
