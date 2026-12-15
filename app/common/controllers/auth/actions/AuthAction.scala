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

package common.controllers.auth.actions

import cats.implicits.*
import com.google.inject.{ImplementedBy, Inject}
import common.config.ApplicationConfig
import common.models.admin.FeatureFlagNameATS.SelfAssessmentServiceToggle
import common.models.{AgentToken, requests}
import play.api.Logging
import play.api.mvc.*
import play.api.mvc.Results.Redirect
import common.repository.TaxsAgentTokenSessionCacheRepository
import common.services.*
import uk.gov.hmrc.auth.core.*
import uk.gov.hmrc.auth.core.retrieve.v2.Retrievals
import uk.gov.hmrc.auth.core.retrieve.~
import uk.gov.hmrc.domain.{Nino, SaUtr, Uar}
import uk.gov.hmrc.http.HeaderCarrier
import uk.gov.hmrc.mongo.cache.DataKey
import uk.gov.hmrc.mongoFeatureToggles.services.FeatureFlagService
import uk.gov.hmrc.play.bootstrap.auth.DefaultAuthConnector
import uk.gov.hmrc.play.http.HeaderCarrierConverter
import common.utils.Globals
import common.models.requests.*

import scala.concurrent.{ExecutionContext, Future}
class AuthImpl(
  override val authConnector: DefaultAuthConnector,
  cc: MessagesControllerComponents,
  taxsAgentTokenSessionCacheRepository: TaxsAgentTokenSessionCacheRepository,
  citizenDetailsService: CitizenDetailsService,
  pertaxAuthService: PertaxAuthService,
  featureFlagService: FeatureFlagService,
  saShutterCheck: Boolean,
  agentTokenCheck: Boolean,
  utrCheck: Boolean
)(implicit
  ec: ExecutionContext,
  appConfig: ApplicationConfig
) extends Auth
    with AuthorisedFunctions
    with Logging {

  override val parser: BodyParser[AnyContent]               = cc.parsers.defaultBodyParser
  override protected val executionContext: ExecutionContext = cc.executionContext

  override def invokeBlock[A](request: Request[A], block: AuthenticatedRequest[A] => Future[Result]): Future[Result] = {
    implicit val hc: HeaderCarrier = HeaderCarrierConverter.fromRequestAndSession(request, request.session)
    (for {
      saFlag <- featureFlagService.get(SelfAssessmentServiceToggle).map(_.isEnabled)
    } yield (saShutterCheck, saFlag) match {
      case (true, false) => Future.successful(serviceUnavailablePage)
      case (_, saFlag)   => handleRequest(request, block, saFlag)
    }).flatten
  }

  private def handleRequest[A](
    request: Request[A],
    block: AuthenticatedRequest[A] => Future[Result],
    isSaEnabled: Boolean
  )(implicit hc: HeaderCarrier): Future[Result] =
    createAuthenticatedRequest(request).flatMap {
      case Right(authenticatedRequest) =>
        val requestAfterCitizenDetailsCall =
          (authenticatedRequest.nino, authenticatedRequest.saUtr, authenticatedRequest.isAgent, isSaEnabled) match {
            case (Some(nino), None, false, true) =>
              citizenDetailsService
                .getMatchingSaUtr(nino.nino)
                .bimap(_ => serviceUnavailablePage, maybeSaUtr => authenticatedRequest.copy(saUtr = maybeSaUtr))
                .value
            case _                               =>
              Future.successful(Right(authenticatedRequest))
          }

        requestAfterCitizenDetailsCall.flatMap {
          case Left(result)   => Future.successful(result)
          case Right(authReq) =>
            (utrCheck, authReq.isAgent, authReq.saUtr) match {
              case (true, false, None) => Future.successful(notAuthorisedPage)
              case _                   => block(authReq)
            }
        }

      case Left(result) => Future.successful(result)
    }

  private def agentTokenCheck[A](
    request: Request[A],
    rq: => AuthenticatedRequest[A]
  )(implicit hc: HeaderCarrier): Future[Either[Result, AuthenticatedRequest[A]]] =
    if (agentTokenCheck) {
      taxsAgentTokenSessionCacheRepository.getFromSession[AgentToken](DataKey(Globals.TAXS_AGENT_TOKEN_KEY)).map {
        case Some(_)                                  => Right(rq)
        case None if missingAgentTokenParams(request) => Left(notAuthorisedPage)
        case None                                     => Right(rq)
      }
    } else {
      Future.successful(Right(rq))
    }

  private def missingAgentTokenParams[A](request: Request[A]): Boolean =
    request.getQueryString(Globals.TAXS_USER_TYPE_QUERY_PARAMETER).isEmpty ||
      request.getQueryString(Globals.TAXS_AGENT_TOKEN_ID).isEmpty

  private def createAuthenticatedRequest[A](request: Request[A])(implicit
    hc: HeaderCarrier
  ): Future[Either[Result, AuthenticatedRequest[A]]] =
    authorised(ConfidenceLevel.L50)
      .retrieve(
        Retrievals.allEnrolments and Retrievals.externalId and Retrievals.credentials and Retrievals.saUtr and Retrievals.nino and Retrievals.confidenceLevel
      ) {
        case Enrolments(enrolments) ~ Some(externalId) ~ Some(credentials) ~ saUtr ~ nino ~ confidenceLevel =>
          val (agentRef, isAgentActive) = extractAgentInfo(enrolments)

          def newRequest: AuthenticatedRequest[A] =
            requests.AuthenticatedRequest(
              userId = externalId,
              agentRef = agentRef,
              saUtr = saUtr.map(SaUtr),
              nino = nino.map(Nino(_)),
              isAgentActive = isAgentActive,
              confidenceLevel = confidenceLevel,
              credentials = credentials,
              request = request
            )
          (agentRef.isDefined, isAgentActive) match {
            case (true, false) => Future.successful(Left(notAuthorisedPage))
            case (true, true)  => agentTokenCheck(request, newRequest)
            case _             => validatePertaxAuth(request, newRequest)
          }
        case _                                                                                              => Future.failed(new RuntimeException("Can't find credentials for user"))
      } recover { case _: NoActiveSession =>
      Left(loginRedirect)
    }

  private def validatePertaxAuth[A](
    request: Request[A],
    newRequest: AuthenticatedRequest[A]
  ): Future[Either[Result, AuthenticatedRequest[A]]] =
    pertaxAuthService.authorise[A, Request[A]](request).map {
      case Some(result) => Left(result)
      case None         => Right(newRequest)
    }

  private def extractAgentInfo(enrolments: Set[Enrolment]): (Option[Uar], Boolean) =
    enrolments
      .find(_.key == "IR-SA-AGENT")
      .map { enrolment =>
        val agentReference = enrolment.identifiers.find(_.key == "IRAgentReference").map(key => Uar(key.value))
        (agentReference, enrolment.isActivated)
      }
      .getOrElse((None, false))

  private def notAuthorisedPage: Result = Redirect(common.controllers.routes.ErrorController.notAuthorised)

  private def serviceUnavailablePage: Result = Redirect(common.controllers.routes.ErrorController.serviceUnavailable)

  private def loginRedirect: Result =
    Redirect(
      appConfig.loginUrl,
      Map(
        "continue_url" -> Seq(appConfig.loginCallback),
        "origin"       -> Seq(appConfig.appName)
      )
    )
}

@ImplementedBy(classOf[AuthImpl])
trait Auth extends ActionBuilder[AuthenticatedRequest, AnyContent] with ActionFunction[Request, AuthenticatedRequest]

class AuthAction @Inject() (
  authConnector: DefaultAuthConnector,
  cc: MessagesControllerComponents,
  taxsAgentTokenSessionCacheRepository: TaxsAgentTokenSessionCacheRepository,
  citizenDetailsService: CitizenDetailsService,
  pertaxAuthService: PertaxAuthService,
  featureFlagService: FeatureFlagService
)(implicit
  ec: ExecutionContext,
  appConfig: ApplicationConfig
) {
  def apply(saShutterCheck: Boolean, agentTokenCheck: Boolean, utrCheck: Boolean): Auth =
    new AuthImpl(
      authConnector,
      cc,
      taxsAgentTokenSessionCacheRepository,
      citizenDetailsService,
      pertaxAuthService,
      featureFlagService,
      saShutterCheck,
      agentTokenCheck,
      utrCheck
    )
}
