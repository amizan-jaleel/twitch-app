package com.twitch.frontend

import cats.effect.*
import cats.syntax.all.*
import fs2.concurrent.*

object UserAction:

  private val FailedStatus = "Error: That didn't work. Please try again."

  /** Runs a request triggered by a DOM event on its own fiber, reporting failure in the status bar.
    *
    * Calico handles an element's events one at a time and cancels the handler when the element is
    * re-rendered. Running the request inside the handler would drop clicks made while it is in
    * flight, cancel it on re-render, and leave the element unresponsive after a failure.
    */
  def runDetached(state: SignallingRef[IO, Model])(action: IO[Unit]): IO[Unit] =
    val clearFailure =
      state.update(m => if m.status.contains(FailedStatus) then m.copy(status = None) else m)
    (clearFailure *> action)
      .handleErrorWith(e =>
        IO.println(s"User action failed: $e") *>
          state.update(_.copy(status = FailedStatus.some)),
      )
      .start
      .void
