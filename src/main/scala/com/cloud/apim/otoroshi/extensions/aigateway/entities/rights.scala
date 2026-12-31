package com.cloud.apim.otoroshi.extensions.aigateway.entities

import otoroshi.env.Env
import otoroshi.models.*
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.JsValue

/**
 * What a user of the backoffice can do with an entity: the rights the admin api applies, on its organization, its teams
 * and its kind. The backoffice routes of an extension only know that there is a user, the rest is up to them.
 */
final case class EntityRights(canRead: Boolean, canWrite: Boolean)

object EntityRights {

  val none: EntityRights = EntityRights(canRead = false, canWrite = false)
  val all: EntityRights = EntityRights(canRead = true, canWrite = true)

  def of(entity: EntityLocationSupport, user: Option[BackOfficeUser])(using env: Env): EntityRights = user.map(_.rights) match {
    case None => none
    case Some(rights) if rights.superAdmin => all
    case Some(rights) =>
      val (tenant, teams, kinds) = (entity.location.tenant, entity.location.teams, EntityKind.of(entity))
      EntityRights(
        canRead = rights.canReadTeams(tenant, teams) && rights.canReadKinds(tenant, teams, kinds),
        canWrite = rights.canWriteTenant(tenant) && rights.canWriteTeams(tenant, teams) && rights.canWriteKinds(tenant, teams, kinds),
      )
  }

  // running the entity of a form calls the server it names, with what its vault references stand for: it takes the
  // rights to save it, where the form puts it and where it already is
  def canSave(form: JsValue, saved: Option[EntityLocationSupport], clazz: Class[?], user: Option[BackOfficeUser])(using env: Env): Boolean =
    of(FakeEntityLocationSupport(EntityLocation.readFromKey(form), EntityKind.ofClass(clazz)), user).canWrite && saved.forall(of(_, user).canWrite)
}
