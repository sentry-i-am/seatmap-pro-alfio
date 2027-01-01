# Seatmap Pro seating for alf.io

This extension lets buyers choose their seats on a [Seatmap Pro](https://seatmap.pro) venue map when they buy
tickets in [alf.io](https://alf.io). Ticket prices, reservations, and payments stay in alf.io. Seatmap Pro draws
the map and keeps each seat from being sold twice.

**Status:** early version. The seat map on the event page needs
[alf.io pull request 1559](https://github.com/alfio-event/alf.io/pull/1559), which is not part of an alf.io release
yet. We tested the extension on a build of that pull request on December 24, 2026.

The repository has two parts:

- `extension/seatmap-pro.js` runs on your alf.io server. It sells the chosen seats in Seatmap Pro and returns them
  when a reservation or a ticket is cancelled.
- `picker/index.html` is the page with the map. alf.io shows it in a frame on the event page.

## What you need

- An alf.io server that contains pull request 1559, and an alf.io administrator account.
- A Seatmap Pro account, a venue drawn in the Seatmap Pro editor, and an event on that venue.
- A place to host one static HTML file over HTTPS.

## Prepare the event in Seatmap Pro

1. In the editor, open the **Admin** panel and copy the **Secret API key** and the **Public API key** from the page of
   your organization. This guide calls the secret key the organization token.
2. Open the event and copy its ID. It is the last part of the address:
   `/app/venues/{venueId}/schemas/{schemaId}/events/{eventId}`.
3. Give every seat that you want to sell a price. A seat without a price is not on sale.
4. Get the ID of each price:

   ```bash
   curl -H "X-API-Key: $SEATMAP_TOKEN" \
     "https://booking.seatmap.pro/api/private/v2.0/event/$EVENT_ID/prices/"
   ```

5. Turn on public booking sessions for your organization. You do this once:

   ```bash
   curl -X PUT -H "X-API-Key: $SEATMAP_TOKEN" -H "Content-Type: application/json" \
     -d '{"publicSessionsEnabled": true}' \
     "https://booking.seatmap.pro/api/private/management/v2.0/session-config/"
   ```

## Publish the map page

Upload `picker/index.html` to a web server that uses HTTPS. The file contains no secrets and needs no build.

The address of the page tells it which event to show:

```text
https://example.com/picker/index.html?event=EVENT_ID&key=PUBLIC_KEY&categories=101:12,102:13
```

| Parameter | Value |
|---|---|
| `event` | The ID of the Seatmap Pro event. |
| `key` | The public API key. Never put the organization token here. |
| `categories` | Pairs of a Seatmap Pro price ID and an alf.io category ID. In the example, seats with price 101 are sold as tickets of category 12. |
| `max` | Optional. The most seats a buyer can choose, 5 by default. Use the same number as the ticket limit per reservation in alf.io, because alf.io ignores a larger selection. |
| `api` | Optional. The address of the Booking API if you run Seatmap Pro on premise. Enter the same address in the **Seatmap Pro** card in alf.io. |

alf.io shows the ID of a category in **Overview** > **Categories** of the event.

## Install the extension in alf.io

1. Open **Extensions** and select **Add new**.
2. In **Scope**, choose your organization. Leave **Event** at **All events**.
3. In **Name**, enter `seatmapPro`.
4. Replace the sample in **Script** with the content of `extension/seatmap-pro.js`, then select **Save**.
5. Open **Configuration**, choose your organization in **Show the configuration of**, and go to **Extensions**.
6. In the **Seatmap Pro** card, enter the organization token and the public key. Leave the event ID and the
   categories empty here, because they differ for each event. Select **Save**.

### Update the extension

Open **Extensions**, select `seatmapPro`, and replace the script with the current content of
`extension/seatmap-pro.js`. Then select **Save**. alf.io keeps your settings. The number after `version`, near the end
of the script, shows which version you have.

| Version | Change |
|---|---|
| 2 | The seat of a single cancelled ticket returns to sale with Seatmap Pro 1.77.0 and later too. With version 1, it stays sold there. If you run Seatmap Pro on premise, update the extension before you update Seatmap Pro. |
| 1 | First version. |

## Turn on seats for an event

1. In alf.io, create the event with one ticket category for each Seatmap Pro price. Set the ticket prices in alf.io,
   because buyers pay the alf.io price.
2. Open the **Configuration** page of the event and type `seat` in **Search settings**.
3. In the **Seat selection** card, set **Buyers choose a seat for each ticket** to **Yes** and enter the address of
   the map page in **Address of the seat map**.
4. In the **Seatmap Pro** card, enter the Seatmap Pro event ID. Then enter the category pairs from the address of the
   map page.
5. Select **Save**.
6. Open the event page, choose a seat, and place a test order. The seat turns gray on the map for other buyers.

## How seats and reservations stay in step

| In alf.io | In Seatmap Pro |
|---|---|
| The buyer selects **Continue** | The seats are sold in one booking session. The session stores the alf.io reservation ID as its reference. |
| Another buyer took the seat first | Nothing is sold. alf.io asks the buyer to choose other seats. |
| The seat belongs to another ticket category | Nothing is sold, and the reason is in the extension log. |
| The buyer cancels the order, or the order expires without payment | All seats of the reservation return to sale. |
| The organizer cancels one ticket | Only the seat of that ticket returns to sale. |
| The organizer cancels the reservation or issues a credit note for it | The remaining seats of the reservation return to sale. |

alf.io frees an unpaid order about 10 minutes after its time runs out, so the seats return with the same delay.

## When something goes wrong

Open **Extensions** > **Show logs** in alf.io.

| Message contains | What to do |
|---|---|
| `set organizationToken, publicKey, eventId and categories` | Fill in the value that is missing in the configuration of the organization or the event. |
| `did not open a session: HTTP 403` | Turn on public booking sessions for your organization. |
| `did not open a session: HTTP 404` | Check the public key and the event ID. Both must come from the same organization. |
| `did not confirm the seats: HTTP 401` or `HTTP 403` | Copy the organization token again. The saved one is wrong or belongs to another organization. |
| `which does not belong to category` | Make the category pairs in the extension settings equal to the pairs in the address of the map page. |
| `answered too slowly` | Check the connection between your server and Seatmap Pro. The answers took longer than 8 seconds, so the extension did not confirm the sale and returned the seats. |
| `Script execution timeout` | Check the same connection. alf.io stops a script after 15 seconds. If the sale was not confirmed yet, Seatmap Pro returns the held seats when the session expires, by default after 15 minutes. If it was confirmed, release the session with the Booking API. If you cancelled a single ticket, return only its seat, as described below for `release these seats by hand`. |
| `"categories" must look like` | Write the category pairs as numbers, for example `101:12,102:13`. |
| `release the seats of reservation` | Seatmap Pro did not confirm that the seats returned to sale. Find the session by the reservation ID and release it with the [Booking API](https://seatmap.pro/knowledge-base/api/booking-sessions/). |
| `release these seats by hand` | The seats of cancelled tickets did not return to sale. The message lists the seat IDs. Return only these seats, because the other tickets of the reservation keep theirs. Find the session by the reservation ID and send the IDs with `session/{id}/release-items`. Seatmap Pro before 1.77.0 uses `booking/revertsale` instead. That call does not check who bought the seats, so first make sure that no newer reservation has them. |

## Limitations

- alf.io shows the ID of the chosen seat under the map, not the section, row, and seat number.
- If alf.io fails to save a reservation after the extension has sold its seats, the seats stay sold in Seatmap Pro.
  The booking session keeps the reservation ID, so you can find such a session and release it.
- Do not return the seat of a valid ticket by hand. Cancel the ticket in alf.io instead. alf.io does not tell the
  extension which reservation a cancelled ticket belongs to. If you cancel the ticket later, the extension returns the
  seat even if another buyer has it by then.
- Standing areas are not supported.
- The texts on the map page are in English.

## Privacy and security

- The organization token stays on your alf.io server. Every alf.io user who can open the configuration of the
  organization can read it.
- The map page receives only the public key, the event ID, and the category pairs.
- The extension sends Seatmap Pro the seat IDs and the reservation ID. It sends no name and no email address.
- The browser sends the category of each seat. The extension checks it against the price in Seatmap Pro, so a buyer
  cannot get an expensive seat for the price of a cheap one.
- The page loads version 1.76.0 of the npm package `@seatmap.pro/renderer` from `cdn.jsdelivr.net`.
- The renderer sends usage statistics to `stat.seatmap.pro`: actions on the map, such as clicks on seats, and the
  address of the map page. List this in your privacy statement.

## Tests

The tests run the script inside the alf.io engine against a stub of the Booking API. You need an alf.io checkout:

```bash
cp tests/SeatmapProExtensionTest.java /path/to/alf.io/src/test/java/alfio/extension/
cd /path/to/alf.io
SEATMAP_PRO_EXTENSION=/path/to/extension/seatmap-pro.js \
  ./gradlew test --tests alfio.extension.SeatmapProExtensionTest
```

## Security reports

Report security issues to hello@seatmap.pro and do not open a public issue for them.

## License

The extension and the map page are licensed under the Apache License 2.0. The Seatmap Pro renderer and services are
covered by the [Seatmap Pro terms of service](https://seatmap.pro/tos/).
