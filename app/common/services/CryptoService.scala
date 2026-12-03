/*
 * Copyright 2026 HM Revenue & Customs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package common.services

import com.google.inject.Inject
import common.config.ApplicationConfig
import common.models.AgentToken
import play.utils.UriEncoding
import uk.gov.hmrc.crypto.{Crypted, Decrypter, Encrypter, PlainText, SymmetricCryptoFactory}
import common.utils.AgentTokenException
import play.api.Logging

import java.time.Instant
import scala.util.matching.Regex

class CryptoService @Inject() ()(implicit val appConfig: ApplicationConfig) extends Logging {

  def key: String      = appConfig.encryptionKey
  def tokenMaxAge: Int = appConfig.encryptionTokenMaxAge

  private def aesCrypto: Encrypter & Decrypter = {
    val gcmCypher = SymmetricCryptoFactory.aesGcmCrypto(key)
    val ecbCypher = SymmetricCryptoFactory.aesCrypto(key)
    SymmetricCryptoFactory.composeCrypto(currentCrypto = ecbCypher, previousDecrypters = List(gcmCypher))
  }

  private def cypherUsed(token: String): String =
    val gcmCypher = SymmetricCryptoFactory.aesGcmCrypto(key)
    try {
      gcmCypher.decrypt(Crypted(token))
      "GCM"
    } catch {
      case _: Exception =>
        "ECB"
    }

  def getAgentToken(token: String): AgentToken = {
    val decryptedToken =
      decryptToken(UriEncoding.decodePath(token, "UTF-8")).value
    val agentToken     = parseToken(decryptedToken)

    val validatedToken = validateTimestamp(agentToken)
    logger.info(
      s"Agent Token decrypted successfully with ${cypherUsed(token)}: agentUar = ${agentToken.agentUar}, utr = ${agentToken.clientUtr}, timeStamp = ${agentToken.timestamp}"
    )
    validatedToken
  }

  protected def decryptToken(token: String): PlainText =
    try aesCrypto.decrypt(Crypted(token))
    catch {
      case exception: Exception =>
        throw AgentTokenException("Cannot decrypt token: '" + token + "'", exception)
    }

  protected def parseToken(decryptedToken: String): AgentToken = {
    val tokenPattern = new Regex("\\w+:\\d{10}:\\d+")

    if (!tokenPattern.pattern.matcher(decryptedToken).matches) {
      throw AgentTokenException("Malformed token content: '" + decryptedToken + "'")
    }

    val splitToken = decryptedToken.split(':')

    AgentToken(agentUar = splitToken(0), clientUtr = splitToken(1), timestamp = splitToken(2).toLong)
  }

  private def validateTimestamp(agentToken: AgentToken): AgentToken = {
    val timeStamp = Instant.ofEpochMilli(agentToken.timestamp)
    val maxAge    = timeStamp.plusSeconds(tokenMaxAge)
    val timeNow   = Instant.now()

    if (timeNow.isAfter(maxAge) || timeNow.isBefore(timeStamp)) {
      throw AgentTokenException(s"Expired token. Time now : $timeNow valid interval : $timeStamp timestamp : $maxAge")
    }
    agentToken
  }
}
