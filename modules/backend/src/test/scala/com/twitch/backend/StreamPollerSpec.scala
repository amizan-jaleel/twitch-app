package com.twitch.backend

import scala.concurrent.duration.*

import cats.effect.*
import cats.effect.std.Queue
import doobie.h2.H2Transactor
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.circe.CirceEntityEncoder.*
import org.http4s.client.Client
import org.http4s.dsl.io.*

import com.twitch.backend.db.PushSubscriptionRow
import com.twitch.core.*

class StreamPollerSpec extends CatsEffectSuite {

  private val category = TwitchCategory("cat1", "Test Game", "https://img.test/art.jpg")

  private def liveStream(startedAt: String): TwitchStream = TwitchStream(
    id = "stream1",
    user_id = "streamer1",
    user_login = "streamer",
    user_name = "Streamer",
    game_id = category.id,
    game_name = category.name,
    `type` = "live",
    title = "Hello",
    viewer_count = 1,
    started_at = startedAt,
    thumbnail_url = "https://img.test/thumb.jpg",
  )

  // The first fetch seeds the poller, so the stream only appears from the second one.
  private def twitchClient(fetches: Ref[IO, Int]): Client[IO] =
    Client.fromHttpApp(HttpApp[IO] {
      case POST -> Root / "oauth2" / "token" =>
        Ok(TwitchTokenResponse("app-token", 3600, None, None, "bearer"))
      case GET -> Root / "helix" / "streams" =>
        for {
          fetch <- fetches.getAndUpdate(_ + 1)
          now <- IO.realTimeInstant
          streams = if fetch == 0 then Nil else List(liveStream(now.toString))
          response <- Ok(TwitchStreamsResponse(streams, None))
        } yield response
      case _ => NotFound()
    })

  private def pollerResource(pushService: PushService): Resource[IO, StreamPoller] =
    for {
      ec <- Resource.eval(IO.executionContext)
      xa <- H2Transactor.newH2Transactor[IO](
        "jdbc:h2:mem:stream_poller_test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "sa",
        "",
        ec,
      )
      _ <- Resource.eval(db.Schema.initDb(xa, SqlDialect.H2))
      followRepo = new db.FollowRepository(xa, SqlDialect.H2)
      pushRepo = new db.PushSubscriptionRepository(xa, SqlDialect.H2)
      _ <- Resource.eval(followRepo.follow("user1", category))
      _ <- Resource.eval(
        pushRepo.savePushSubscription(userId = "user1", deviceToken = "token1", platform = "ios"),
      )
      settings <- Resource.eval(AppSettings.load)
      fetches <- Resource.eval(IO.ref(0))
      queues <- Resource.eval(
        IO.ref(Map.empty[String, (String, Queue[IO, StreamNotification])]),
      )
      poller <- Resource.eval(
        StreamPoller.make(
          client = twitchClient(fetches),
          clientId = "test-client-id",
          clientSecret = "test-client-secret",
          followRepo = followRepo,
          ignoredStreamerRepo = new db.IgnoredStreamerRepository(xa, SqlDialect.H2),
          notificationQueues = queues,
          pushRepo = pushRepo,
          pushService = Some(pushService),
          settings = settings.copy(pollerInterval = 50.millis),
          tagFilterRepo = new db.TagFilterRepository(xa, SqlDialect.H2),
        ),
      )
    } yield poller

  test("stopping the poller cancels an in-flight push send") {
    for {
      started <- IO.deferred[Unit]
      cancelled <- IO.ref(false)
      pushService = new PushService {
        def sendBatch(
          subscriptions: List[PushSubscriptionRow],
          notifications: List[StreamNotification],
        ): IO[Unit] =
          (started.complete(()) *> IO.never[Unit]).onCancel(cancelled.set(true))
      }
      _ <- pollerResource(pushService).use { poller =>
        poller.pollForever.background.surround(started.get.timeout(10.seconds))
      }
      wasCancelled <- cancelled.get
    } yield assert(wasCancelled, "push send outlived the poller")
  }

}
