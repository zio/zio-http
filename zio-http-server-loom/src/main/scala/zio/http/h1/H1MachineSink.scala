package zio.http.h1

import zio.http.stream.{H1State, H1StreamMachine, In, Out, Phase, StreamError, Transition}

/**
 * The server-side [[H1BodySink]]: the pure `H1StreamMachine` decides framing
 * legality, body caps, trailer validation and the message lifecycle for every
 * decoded request.
 *
 * This lives in the server-loom module but in the codec's own package name, so
 * it sees the `private[h1]` SPI across the one-way build edge (`serverLoom ->
 * h1Codec`); the codec never depends on the server.
 *
 * Mapping is total and 1:1: each [[H1BodyEvent]] maps to exactly one
 * `zio.http.stream.In` ([[H1MachineSink.toIn]]) and each machine `Out` maps to
 * exactly one [[H1BodyDecision]] ([[H1MachineSink.toDecision]]). One machine
 * instance is used per connection, and every `Head` event starts a fresh
 * `initial` state, so a machine never outlives its message.
 */
private[h1] final class H1MachineSink(
  limits: H1Limits,
  maxBodyBytes: Long = Long.MaxValue,
) extends H1BodySink {

  private val machine                = new H1StreamMachine(limits, maxBodyBytes)
  private var state: H1State         = machine.initial
  private var lastEffects: List[Out] = Nil

  /** The ordered machine effects of the most recent non-abort event. */
  def out: List[Out] = lastEffects

  /** Body bytes the machine still wants; `0` means the body is complete. */
  override def demand: Int = machine.demand(state)

  /** The terminal machine failure, if the message failed. */
  def failure: Option[H1Error] = state.failure.flatMap(_.h1Error)

  /** The current lifecycle phase (exposed for tests and driver assertions). */
  def phase: Phase = state.phase

  def onEvent(event: H1BodyEvent): H1BodyDecision = {
    val from       = event match {
      case _: H1BodyEvent.Head => machine.initial
      case _                   => state
    }
    val transition = machine.onFrame(from, H1MachineSink.toIn(event))
    state = transition.state
    event match {
      // An abort is the decoder's terminal notification: keep the effects of
      // the event that decided the message (Respond/CloseConnection) intact.
      case H1BodyEvent.Abort(_) => ()
      // Every head starts a new message: replacing (never appending to) the
      // previous message's effects is the invariant `H1Transport` relies on.
      case _: H1BodyEvent.Head  => lastEffects = transition.out
      case _                    => lastEffects = transition.out
    }
    H1MachineSink.toDecision(event, transition)
  }
}

private[h1] object H1MachineSink {

  /** Total event -> machine input mapping: one `In` per event. */
  private[h1] def toIn(event: H1BodyEvent): In =
    event match {
      case H1BodyEvent.Head(method, headers)        => In.H1Head(method, headers)
      case H1BodyEvent.ChunkSize(size)              => In.ChunkSize(size)
      case H1BodyEvent.Data(bytes)                  => In.Data(bytes)
      case H1BodyEvent.ChunkEnd                     => In.ChunkEnd
      case H1BodyEvent.EndWithTrailers(trailers, n) => In.EndWithTrailers(trailers, n)
      case H1BodyEvent.End                          => In.End
      case H1BodyEvent.Abort(_)                     => In.Abort
    }

  /**
   * Total machine output -> single sink decision mapping. A failure is
   * absorbing and must win over every other effect of the same transition; an
   * accepted head supplies the framing; otherwise the first body effect in
   * `Trailers` > `Deliver` > `End` order answers, and an effect with no
   * decoder-visible answer (`Continue100`, `CloseConnection`, reset, ...) is
   * `Continue`. `CloseConnection` is connection-scoped and has no decoder
   * decision: the transport applies it from [[H1MachineSink.out]]. H2-only
   * effects cannot arise from the H1 sink.
   */
  private[h1] def toDecision(
    event: H1BodyEvent,
    transition: Transition[H1State, Out],
  ): H1BodyDecision = {
    // One allocation-free scan of the effects the machine already produced.
    var rest: List[Out]                 = transition.out
    var respond                         = false
    var endStream                       = false
    var trailers: List[H1Header] | Null = null
    var delivered                       = -1
    while (rest.nonEmpty) {
      rest.head match {
        case Out.Respond(_)       => respond = true
        case Out.EndStream        => endStream = true
        case Out.Trailers(fields) => trailers = fields
        case Out.Deliver(bytes)   => delivered = bytes
        case _                    => ()
      }
      rest = rest.tail
    }
    // A failure that produced a response is absorbing: it wins over the head
    // acceptance and every body effect of the same transition.
    val failError: H1Error | Null       =
      if (respond) {
        transition.state.failure match {
          case Some(streamError) =>
            streamError.h1Error match {
              case Some(error) => error
              case None        => null
            }
          case None              => null
        }
      } else null
    if (failError != null) H1BodyDecision.Fail(failError)
    else if (event.isInstanceOf[H1BodyEvent.Head] && transition.state.failure.isEmpty)
      H1BodyDecision.HeadAccepted(transition.state.framing, transition.state.expectContinue)
    else if (trailers != null) H1BodyDecision.Trailers(trailers, endStream)
    else if (delivered >= 0) H1BodyDecision.Deliver(delivered, endStream)
    else if (endStream) H1BodyDecision.End
    else H1BodyDecision.Continue
  }

  /** The status mapping the machine applies to an H1 failure. */
  private[h1] def statusOf(error: H1Error): Int = StreamError.H1(error).h1Status
}
