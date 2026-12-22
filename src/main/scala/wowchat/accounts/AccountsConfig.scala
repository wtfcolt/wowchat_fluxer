package wowchat.accounts

import com.typesafe.config.Config
import wowchat.fluxer.{FluxerDiscovery, Redaction}

import scala.collection.JavaConverters._

// Settings of the !register command.
//  soapUrl / soapUser / soapPassword: the worldserver's SOAP interface and an administrator account on it.
//  allowedRoles: Fluxer role IDs that may register. Empty allows everyone.
//  realmlist: shown in the DM, if set.
//  registryFile: remembers which Fluxer user created which accounts. Never contains passwords.
case class AccountsConfig(soapUrl: String,
                          soapUser: String,
                          soapPassword: String,
                          allowedRoles: Set[String] = Set.empty,
                          maxPerUser: Int = 1,
                          realmlist: Option[String] = None,
                          registryFile: String = "accounts.json") {

  // Never print the password.
  override def toString: String = {
    s"AccountsConfig(soapUrl=$soapUrl, soapUser=$soapUser, soapPassword=${Redaction.Placeholder}, " +
      s"allowedRoles=$allowedRoles, maxPerUser=$maxPerUser, realmlist=$realmlist, registryFile=$registryFile)"
  }
}

object AccountsConfig {

  // Parses the optional "accounts" section. None if the feature is not enabled.
  def fromConfig(config: Config): Option[AccountsConfig] = {
    def opt(path: String): Option[String] = {
      if (config.hasPath(path)) Option(config.getString(path)).map(_.trim).filter(_.nonEmpty) else None
    }

    def required(path: String, variable: Option[String] = None): String = opt(path).getOrElse(
      throw new IllegalArgumentException(s"accounts.$path is not set." +
        variable.fold("")(v => s" Set the $v environment variable or accounts.$path in the configuration file.")))

    if (!opt("enabled").exists(v => Set("1", "true", "y", "yes").contains(v.toLowerCase))) {
      None
    } else {
      val soapUrl = required("soap_url")
      FluxerDiscovery.validateUrl(soapUrl, Set("http", "https"), "accounts.soap_url")
        .left.foreach(error => throw new IllegalArgumentException(error))

      val roles = if (config.hasPath("allowed_roles")) config.getStringList("allowed_roles").asScala.map(_.trim).toSet else Set.empty[String]
      // Names are refused because any guild the bot is in could have a role with the same name.
      roles.find(role => !role.matches("\\d+")).foreach(role => throw new IllegalArgumentException(
        s"""accounts.allowed_roles must contain role IDs, not names ("$role")."""))

      val maxPerUser = if (config.hasPath("max_per_user")) config.getInt("max_per_user") else 1
      if (maxPerUser < 1) {
        throw new IllegalArgumentException("accounts.max_per_user must be at least 1.")
      }

      Some(AccountsConfig(
        soapUrl,
        required("soap_user", Some("ACCOUNTS_SOAP_USER")),
        required("soap_password", Some("ACCOUNTS_SOAP_PASSWORD")),
        roles,
        maxPerUser,
        opt("realmlist"),
        opt("registry_file").getOrElse("accounts.json")
      ))
    }
  }
}
