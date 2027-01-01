/*
 * Seatmap Pro seating for alf.io
 * SPDX-License-Identifier: Apache-2.0
 *
 * alf.io decides when a reservation starts and ends. This script repeats those decisions in Seatmap Pro:
 * - RESERVATION_SEATS_LOCK sells the chosen seats in one Seatmap Pro booking session. The session stores the
 *   alf.io reservation ID as its reference. A confirmed session does not expire, so Seatmap Pro never frees
 *   a seat that alf.io still holds.
 * - RESERVATION_EXPIRED, RESERVATION_CANCELLED and RESERVATION_CREDIT_NOTE_ISSUED find the session by the
 *   reservation ID and release its seats.
 * - TICKET_CANCELLED releases the seats of the cancelled tickets only.
 *
 * alf.io does not allow a named function to call another named function, so the helpers are methods of an object.
 */
var seatmap = {
    // The settings of the event, or null if the event does not use Seatmap Pro.
    readSettings: function readSettings() {
        var p = extensionParameters;
        if (!p.eventId || !p.organizationToken) {
            return null;
        }
        var apiUrl = ('' + (p.apiUrl || 'https://booking.seatmap.pro')).trim().replace(/\/+$/, '');
        if (!/^(https:\/\/|http:\/\/localhost(:|\/|$))/.test(apiUrl)) {
            throw new Error('Seatmap Pro: "apiUrl" must start with https://');
        }
        return {
            apiUrl: apiUrl,
            eventId: ('' + p.eventId).trim(),
            publicKey: ('' + (p.publicKey || '')).trim(),
            organizationToken: ('' + p.organizationToken).trim()
        };
    },

    // The alf.io category ID of each Seatmap Pro price ID.
    readCategories: function readCategories() {
        var categoryByPrice = {};
        var pairs = ('' + (extensionParameters.categories || '')).split(',');
        for (var i = 0; i < pairs.length; i++) {
            var pair = /^\s*(\d+)\s*:\s*(\d+)\s*$/.exec(pairs[i]);
            if (!pair) {
                throw new Error('Seatmap Pro: "categories" must look like 101:12,102:13');
            }
            categoryByPrice[pair[1]] = pair[2];
        }
        return categoryByPrice;
    },

    // The public endpoints get no token: the session ID is the credential.
    callPublic: function callPublic(settings, path, headers, body) {
        return simpleHttpClient.post(settings.apiUrl + '/api/public/v2.0/session/' + path, headers, body);
    },

    callPrivate: function callPrivate(settings, method, path, body) {
        return simpleHttpClient.method(method, settings.apiUrl + '/api/private/v2.0/' + path,
            { 'X-API-Key': settings.organizationToken, 'Accept': 'application/json' }, body);
    },

    // Releases a session in any state. Returns false if Seatmap Pro did not confirm the release.
    releaseSession: function releaseSession(settings, sessionId) {
        for (var attempt = 0; attempt < 2; attempt++) {
            try {
                if (seatmap.callPrivate(settings, 'POST', 'session/' + sessionId + '/release', null).isSuccessful()
                    || seatmap.callPrivate(settings, 'POST', 'session/' + sessionId + '/cancel', null).isSuccessful()) {
                    return true;
                }
            } catch (e) {
                console.warn('Seatmap Pro: release attempt failed: ' + e);
            }
        }
        return false;
    },

    // Sells the seats and returns the result for alf.io.
    lockSeats: function lockSeats(settings) {
        var startedAt = Date.now();
        var categoryByPrice = seatmap.readCategories();
        var categoryBySeat = {};
        var requested = [];
        for (var i = 0; i < seats.size(); i++) {
            var seatId = '' + seats.get(i).seatId;
            if (!/^\d{1,15}$/.test(seatId)) {
                return { locked: false, unavailableSeats: [seatId] };
            }
            categoryBySeat[seatId] = '' + seats.get(i).ticketCategoryId;
            requested.push(Number(seatId));
        }

        var created = seatmap.callPublic(settings, '', { 'Idempotency-Key': 'alfio-' + reservationId },
            { eventId: settings.eventId, publicKey: settings.publicKey });
        if (!created.isSuccessful()) {
            throw new Error('Seatmap Pro did not open a session: HTTP ' + created.getCode());
        }
        var sessionId = '' + created.getJsonBody().sessionId;

        var refused = null;
        var problem = null;
        try {
            var held = seatmap.callPublic(settings, sessionId + '/checkout', {}, { seats: requested });
            if (held.isSuccessful()) {
                var lines = held.getJsonBody().cart.seats;
                if (lines.size() !== requested.length) {
                    problem = 'Seatmap Pro held ' + lines.size() + ' of ' + requested.length + ' seats';
                }
                // The browser sends the category, so check it against the price of the seat.
                for (var j = 0; j < lines.size() && !problem; j++) {
                    var line = lines.get(j);
                    var id = '' + Math.round(line.id);
                    var priceId = '' + Math.round(line.priceId);
                    if (categoryByPrice[priceId] !== categoryBySeat[id]) {
                        problem = 'seat ' + id + ' has price ' + priceId + ', which does not belong to category ' + categoryBySeat[id];
                    }
                }
                // alf.io stops a script after 15 seconds. If it stopped this one right after the confirmation, the
                // seats would stay sold without a reservation. An unconfirmed session expires by itself.
                if (!problem && Date.now() - startedAt > 8000) {
                    problem = 'Seatmap Pro answered too slowly, the seats were not confirmed';
                }
                if (!problem) {
                    var sold = seatmap.callPrivate(settings, 'POST', 'session/' + sessionId + '/confirm',
                        { reference: '' + reservationId });
                    if (sold.isSuccessful()) {
                        return { locked: true };
                    }
                    problem = 'Seatmap Pro did not confirm the seats: HTTP ' + sold.getCode();
                }
            } else {
                refused = [];
                var error = held.getJsonBody();
                if (error && error.conflicts && error.conflicts.seats) {
                    for (var k = 0; k < error.conflicts.seats.size(); k++) {
                        refused.push('' + Math.round(error.conflicts.seats.get(k)));
                    }
                }
                console.log('Seatmap Pro refused the seats: HTTP ' + held.getCode() + ' ' + (error ? error.errorCode : ''));
            }
        } catch (e) {
            problem = 'request to Seatmap Pro failed: ' + e;
        }

        if (!seatmap.releaseSession(settings, sessionId)) {
            console.error('Seatmap Pro: check the seats of reservation ' + reservationId + ', the release was not confirmed');
        }
        if (problem) {
            console.error('Seatmap Pro: ' + problem);
        }
        // Without a list, alf.io reports every requested seat as unavailable.
        return { locked: false, unavailableSeats: refused || [] };
    },

    releaseReservations: function releaseReservations(settings) {
        for (var it = reservationIds.iterator(); it.hasNext();) {
            var id = '' + it.next();
            var sessions = null;
            for (var attempt = 0; attempt < 2 && !sessions; attempt++) {
                try {
                    var found = seatmap.callPrivate(settings, 'GET', 'session/?state=CONFIRMED&eventId=' + settings.eventId
                        + '&reference=' + id, null);
                    sessions = found.isSuccessful() ? found.getJsonBody() : null;
                } catch (e) {
                    console.warn('Seatmap Pro: session search failed: ' + e);
                }
            }
            var released = sessions !== null;
            for (var j = 0; released && j < sessions.size(); j++) {
                released = seatmap.releaseSession(settings, '' + sessions.get(j).id);
            }
            if (!released) {
                console.error('Seatmap Pro: release the seats of reservation ' + id + ' by hand');
            }
        }
        return true;
    },

    // Returns seats that these sessions sold. A session ignores a seat that it did not sell or has already returned.
    releaseItems: function releaseItems(settings, sessions, ids) {
        var returned = sessions.size() > 0;
        for (var i = 0; returned && i < sessions.size(); i++) {
            returned = seatmap.callPrivate(settings, 'POST', 'session/' + sessions.get(i) + '/release-items', { seats: ids })
                .isSuccessful();
        }
        return returned;
    },

    // alf.io passes the seats of the cancelled tickets but no reservation. Seatmap Pro before 1.77.0 returns such seats
    // to sale. Later versions refuse and name the booking sessions that sold them, so the seats return through these.
    releaseTickets: function releaseTickets(settings) {
        var ids = [];
        var list = [];
        for (var it = seatIds.iterator(); it.hasNext();) {
            var id = '' + it.next();
            if (/^\d{1,15}$/.test(id)) {
                ids.push(Number(id));
                list.push({ id: Number(id) });
            }
        }
        if (list.length === 0) {
            return true;
        }
        var sessions = null;
        for (var attempt = 0; attempt < 2; attempt++) {
            try {
                // Once the sessions are known, only they are asked again: another buyer may have the seats by then.
                if (!sessions) {
                    var answer = seatmap.callPrivate(settings, 'POST', 'booking/revertsale?eventId=' + settings.eventId,
                        { sessionId: 'alfio-ticket-cancelled', seats: list });
                    if (answer.isSuccessful()) {
                        return true;
                    }
                    var refusal = answer.getJsonBody();
                    if (refusal && '' + refusal.errorCode === 'SESSION_SOLD') {
                        sessions = refusal.sessions;
                    }
                }
                if (sessions && seatmap.releaseItems(settings, sessions, ids)) {
                    return true;
                }
            } catch (e) {
                console.warn('Seatmap Pro: seat release failed: ' + e);
            }
        }
        console.error('Seatmap Pro: release these seats by hand: ' + JSON.stringify(ids));
        return true;
    }
};

function getScriptMetadata() {
    return {
        id: 'seatmapPro',
        displayName: 'Seatmap Pro',
        version: 2,
        async: false,
        events: [
            'RESERVATION_SEATS_LOCK',
            'RESERVATION_EXPIRED',
            'RESERVATION_CANCELLED',
            'RESERVATION_CREDIT_NOTE_ISSUED',
            'TICKET_CANCELLED'
        ],
        parameters: {
            fields: [
                { name: 'organizationToken', description: 'Seatmap Pro organization token (secret)', type: 'TEXT', required: false },
                { name: 'publicKey', description: 'Seatmap Pro public key', type: 'TEXT', required: false },
                { name: 'eventId', description: 'Seatmap Pro event ID (set it for each event)', type: 'TEXT', required: false },
                { name: 'categories', description: 'Seatmap Pro price ID : alf.io category ID, for example 101:12,102:13 (set it for each event)', type: 'TEXT', required: false },
                { name: 'apiUrl', description: 'Booking API address, if it is not https://booking.seatmap.pro', type: 'TEXT', required: false }
            ],
            configurationLevels: ['ORGANIZATION', 'EVENT']
        }
    };
}

function executeScript(scriptEvent) {
    var name = '' + scriptEvent;
    var settings = seatmap.readSettings();
    if (name === 'RESERVATION_SEATS_LOCK') {
        if (!settings || !settings.publicKey) {
            throw new Error('Seatmap Pro: set organizationToken, publicKey, eventId and categories for this event');
        }
        return seatmap.lockSeats(settings);
    }
    if (!settings) {
        return true;
    }
    if (name === 'TICKET_CANCELLED') {
        return seatmap.releaseTickets(settings);
    }
    return seatmap.releaseReservations(settings);
}
