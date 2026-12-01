//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using dep "dev.zio::zio-schema-derivation:1.9.2"
//> using file Tally.scala
// Run from this folder:  scala-cli run ServerSentEventsPoll.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.liveupdates.ServerSentEventsPoll"

package example.liveupdates

import zio._

import zio.stream.SubscriptionRef

import zio.http._
import zio.http.template2._

/**
 * Push Live Updates to the Browser — Stream Updates with Server-Sent Events
 *
 * Every browser that opens http://localhost:8080 subscribes to `/tally`, a
 * stream of server-sent events. A vote is an ordinary `POST /vote/<choice>`
 * request, and each vote pushes the new totals to every open page.
 */
object ServerSentEventsPoll extends ZIOAppDefault {

  val page: Dom =
    html(
      head(title("Tabs or spaces?")),
      body(
        h1("Tabs or spaces?"),
        p("Tabs: ", span(id := "tabs", "0"), ", spaces: ", span(id := "spaces", "0")),
        button(id := "vote-tabs", "Vote for tabs"),
        button(id := "vote-spaces", "Vote for spaces"),
        script.inlineJs(
          """
          const events = new EventSource('/tally');
          events.onmessage = (event) => {
            const tally = JSON.parse(event.data);
            document.getElementById('tabs').textContent = tally.tabs;
            document.getElementById('spaces').textContent = tally.spaces;
          };
          for (const choice of ['tabs', 'spaces']) {
            document.getElementById('vote-' + choice).onclick = () =>
              fetch('/vote/' + choice, { method: 'POST' });
          }
          """,
        ),
      ),
    )

  def routes(poll: SubscriptionRef[Tally]): Routes[Any, Response] =
    Routes(
      Method.GET / Root                       -> handler(Response.html(page)),
      Method.GET / "tally"                    -> handler {
        Response.fromServerSentEvents(poll.changes.map(tally => ServerSentEvent(tally)))
      },
      Method.POST / "vote" / string("choice") -> handler { (choice: String, _: Request) =>
        poll.update(_.vote(choice)).as(Response.ok)
      },
    )

  def run =
    SubscriptionRef
      .make(Tally.empty)
      .flatMap(poll => Server.serve(routes(poll)))
      .provide(Server.default)
}
