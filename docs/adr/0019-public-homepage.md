# ADR-0019: The homepage is public, and its animation never touches the payment system

- **Status:** Proposed
- **Date:** 2027-01-01
- **Implementation:** complete and covered by tests, see [Verification](#verification)

## Context

`/` used to redirect to the operator desk. Online, a visitor who had never heard of Settle therefore met a sign-in form and learned nothing. A homepage should explain the idea in a few seconds, and let people try what happens when a bank goes down.

It is also the first page that is open to the whole internet, in front of a console that is not.

## Decision

- **`/` shows a homepage.** The desk stays at `/console/desk.html`. "Log in" leads there, and Settle asks for a login if it needs one.
- **The public files are listed one by one** in `WebSecurity`, for `GET` only. Anything else added to the folder needs a login until somebody adds it to the list.
- **The animation runs in the visitor's browser alone.** It never starts a payment or stops a bank. The page's only request to the application asks whether guests are let in. The page says next to the counters, and again at its foot, that it is an illustration.
- **Numbers that are presented as real come from the published runs.** The 8,646 dots and 105 crashes are the sum of the eight [chaos runs](../design/chaos-testing.md#results) with seeds 1001 to 1008, and the page links to them.
- **It is built like the console** ([ADR-0010](0010-operator-console-as-static-pages.md)): plain HTML, CSS and JavaScript, the bundled font, and the same strict Content-Security-Policy. It loads none of the console's styles or scripts, so neither can break or slow down the other.
- **It draws only what somebody can see.** Drawing stops when the picture is out of sight, the tab is hidden or the visitor pauses it. Phones get fewer moving payments. Someone who asked their device for less motion gets a still picture and can use every control.

## Alternatives considered

- **Let visitors stop the real simulated banks.** More impressive, but one visitor would break the demonstration for everybody else, and the failure controls would be open to the internet.
- **Open the whole `/home/` folder.** One line shorter. A file put there by mistake would be public at once.
- **Host the homepage on the documentation site.** It would answer while Settle is asleep on its free host. But the address people are given is Settle's, and two sites would have to be kept in step.
- **An animation library.** The picture is a few hundred circles on a canvas. A library would weigh more than the page.

## Consequences

- The page explains the idea but proves nothing. The proof is in the failure lab and the chaos runs, and the page links to both.
- "Paid twice: 0" is part of the illustration and not a measurement.
- Settle's free host still has to wake up before the homepage appears.
- The numbers are written in the page. If the published runs are ever replaced, the page has to change too.

## Measurements

On 2027-01-01, with a local copy on 4 shared virtual CPUs and no graphics card.

| What | Result |
|---|---|
| Lighthouse, mobile, three runs | Performance 100, accessibility 100, layout shift 0, largest paint about 0.76 s |
| Size | 80 KB in 6 requests, of which the font is 47 KB |
| The page's own work for one frame, processor slowed down 4 times | Median 3.3 ms in the demo. Median 5.2 ms and 95th percentile 7.1 ms with 560 payments waiting. One frame at 60 per second has 16.7 ms |
| Frames per second, processor not slowed down | 61 at normal resolution and 54 at double resolution, all drawn by the processor |

The frame rate on a real laptop with a graphics card has not been measured.

## Verification

| Part of the decision | Test |
|---|---|
| Every static file is requested without a login, and only those on a second list, written in the test, are served | `OperatorLoginTest` |
| `/` shows the homepage, and the console's pages are still served | `ConsoleApiTest` |
| What the page requests; the demo, every control, pause, reduced motion, drawing out of sight, keyboard, 360 pixels, links | `HomepageBrowserTest` |
