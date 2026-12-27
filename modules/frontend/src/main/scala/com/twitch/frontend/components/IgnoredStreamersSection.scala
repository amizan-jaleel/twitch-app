package com.twitch.frontend.components

import calico.*
import calico.html.io.{*, given}
import cats.effect.*
import cats.syntax.all.*
import fs2.Stream
import fs2.concurrent.*
import fs2.dom.*

import com.twitch.core.*
import com.twitch.frontend.{ApiClient, Defaults, IgnoredStreamerState, Model, UserAction}

object IgnoredStreamersSection:

  // Follows the query in state rather than input events, so "Clear" also cancels a search.
  private def searchChannelsOnQueryChange(state: SignallingRef[IO, Model]): IO[Unit] =
    state
      .map(_.ignoredStreamers.searchQuery.trim)
      .changes
      .discrete
      .debounce(Defaults.SearchDebounce)
      .switchMap { query =>
        val search = if query.length >= 2 then ApiClient.searchChannels(query) else IO.pure(Nil)
        Stream.exec(
          search.flatMap(results =>
            state.update(m =>
              m.copy(ignoredStreamers = m.ignoredStreamers.copy(searchResults = results)),
            ),
          ),
        )
      }
      .compile
      .drain

  def ignoredStreamersPanel(state: SignallingRef[IO, Model]): Resource[IO, HtmlDivElement[IO]] =
    searchChannelsOnQueryChange(state).background *> panelView(state)

  private def panelView(state: SignallingRef[IO, Model]): Resource[IO, HtmlDivElement[IO]] =
    div(
      cls := "w-full mb-6",
      div(
        cls := "bg-twitch-dark-card border border-gray-800 rounded-xl p-4 flex flex-col gap-4",
        p(cls := "text-sm text-gray-400 font-medium", "Ignored streamers (won't notify you):"),
        // Streamer pills
        div(
          cls := "flex flex-wrap gap-2",
          children <-- state.map(m => m.ignoredStreamers.streamers.map(s => streamerPill(state, s))),
        ),
        // Empty state
        div(
          cls <-- state.map { m =>
            if m.ignoredStreamers.streamers.isEmpty then List("text-xs", "text-gray-500", "italic")
            else List("hidden")
          },
          "No ignored streamers yet. Search below or use the 🚫 button on notifications.",
        ),
        // Search input
        p(cls := "text-sm text-gray-400 font-medium mt-2", "Search streamers to ignore:"),
        div(
          cls := "relative",
          div(
            cls := "flex gap-2",
            input.withSelf { self =>
              (
                typ := "text",
                placeholder := "Type a streamer name...",
                cls := "bg-twitch-dark border border-gray-700 text-white placeholder-gray-500 rounded-lg px-3 py-1.5 text-sm w-64 focus:outline-none focus:ring-2 focus:ring-twitch-purple focus:border-transparent transition-all",
                value <-- state.map(_.ignoredStreamers.searchQuery),
                onInput --> {
                  _.foreach(_ =>
                    self
                      .value
                      .get
                      .flatMap(q =>
                        state.update(m =>
                          m.copy(ignoredStreamers = m.ignoredStreamers.copy(searchQuery = q)),
                        ),
                      ),
                  )
                },
              )
            },
            button(
              cls := "bg-gray-700 hover:bg-gray-600 text-gray-400 text-sm px-3 py-1.5 rounded-lg transition-colors cursor-pointer",
              "Clear",
              onClick --> {
                _.foreach(_ =>
                  state.update(m =>
                    m.copy(ignoredStreamers =
                      m.ignoredStreamers.copy(searchQuery = "", searchResults = Nil),
                    ),
                  ),
                )
              },
            ),
          ),
          // Search results dropdown
          div(
            cls <-- state.map { m =>
              if m.ignoredStreamers
                  .searchResults
                  .isEmpty || m.ignoredStreamers.searchQuery.trim.length < 2
              then List("hidden")
              else
                List(
                  "absolute",
                  "z-10",
                  "mt-1",
                  "w-full",
                  "bg-twitch-dark",
                  "border",
                  "border-gray-700",
                  "rounded-lg",
                  "shadow-lg",
                  "max-h-60",
                  "overflow-y-auto",
                )
            },
            children <-- state.map { m =>
              val ignoredIds = m.ignoredStreamers.streamers.map(_.streamerId).toSet
              m.ignoredStreamers.searchResults.map { channel =>
                searchResultRow(state, channel, ignoredIds.contains(channel.id))
              }
            },
          ),
        ),
      ),
    )

  private def searchResultRow(
    state: SignallingRef[IO, Model],
    channel: TwitchChannel,
    alreadyIgnored: Boolean,
  ): Resource[IO, HtmlDivElement[IO]] =
    div(
      cls := "flex items-center justify-between px-3 py-2 hover:bg-gray-800 transition-colors",
      div(
        cls := "flex items-center gap-2",
        img(
          src := channel.thumbnail_url,
          cls := "w-6 h-6 rounded-full",
          alt := channel.display_name,
        ),
        span(cls := "text-white text-sm", channel.display_name),
        span(cls := "text-gray-500 text-xs", s"(${channel.broadcaster_login})"),
        if channel.is_live then span(cls := "text-twitch-live text-xs font-medium ml-1", "● LIVE")
        else span(cls := "text-gray-600 text-xs ml-1", "offline"),
      ),
      if alreadyIgnored then span(cls := "text-gray-500 text-xs italic", "already ignored")
      else
        button(
          cls := "bg-twitch-danger hover:opacity-80 text-white text-xs px-2.5 py-1 rounded-lg transition-colors cursor-pointer",
          "Ignore",
          onClick --> {
            _.foreach(_ =>
              UserAction.runDetached(state)(
                ApiClient
                  .addIgnoredStreamer(
                    streamerId = channel.id,
                    streamerLogin = channel.broadcaster_login,
                    streamerName = channel.display_name,
                  ) *>
                  ApiClient
                    .fetchIgnoredStreamers
                    .flatMap(streamers =>
                      state.update(m =>
                        m.copy(ignoredStreamers = IgnoredStreamerState(streamers = streamers)),
                      ),
                    ),
              ),
            )
          },
        ),
    )

  private def streamerPill(
    state: SignallingRef[IO, Model],
    streamer: IgnoredStreamer,
  ): Resource[IO, HtmlSpanElement[IO]] =
    span(
      cls := "bg-twitch-danger text-white text-xs px-2.5 py-1 rounded-full flex items-center gap-1.5",
      streamer.streamerName,
      button(
        cls := "hover:text-gray-300 text-white font-bold cursor-pointer text-xs leading-none",
        "✕",
        onClick --> {
          _.foreach(_ =>
            UserAction.runDetached(state)(
              ApiClient.removeIgnoredStreamer(streamer.streamerId) *>
                ApiClient
                  .fetchIgnoredStreamers
                  .flatMap(streamers =>
                    state.update(m =>
                      m.copy(ignoredStreamers = m.ignoredStreamers.copy(streamers = streamers)),
                    ),
                  ),
            ),
          )
        },
      ),
    )

  def ignoreButton(
    state: SignallingRef[IO, Model],
    notification: StreamNotification,
  ): Resource[IO, HtmlButtonElement[IO]] =
    button(
      cls := "text-gray-500 hover:text-twitch-danger text-xs transition-colors cursor-pointer",
      title := s"Ignore ${notification.streamerName}",
      "🚫",
      onClick --> {
        _.foreach(_ =>
          UserAction.runDetached(state)(
            ApiClient.addIgnoredStreamer(
              streamerId = notification.streamerId,
              streamerLogin = notification.streamerLogin,
              streamerName = notification.streamerName,
            ) *>
              ApiClient
                .fetchIgnoredStreamers
                .flatMap(streamers =>
                  state.update(m =>
                    m.copy(ignoredStreamers = m.ignoredStreamers.copy(streamers = streamers)),
                  ),
                ),
          ),
        )
      },
    )
