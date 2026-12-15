package com.eventpilot.session;

import com.eventpilot.application.EventRepository;
import com.eventpilot.application.VenueCatalog;
import com.eventpilot.domain.AgendaItem;
import com.eventpilot.domain.AgendaItemType;
import com.eventpilot.domain.Attendee;
import com.eventpilot.domain.Event;
import com.eventpilot.domain.Speaker;
import com.eventpilot.domain.TimeWindow;
import com.eventpilot.domain.state.LifecycleAction;
import java.time.LocalDateTime;
import java.util.List;

/**
 * The known starting state of an evaluation session (documented in requirement.md), so that
 * requests about "the event" have something real to work on. It is written straight into the
 * repository, so it is not part of the undo history: undo only reverts changes made in the
 * session itself.
 */
public final class SessionSeed {

    public static final String EVENT_NAME = "York AI Student Summit";
    public static final LocalDateTime START = LocalDateTime.of(2027, 3, 18, 9, 0);
    public static final LocalDateTime END = LocalDateTime.of(2027, 3, 18, 17, 0);

    private SessionSeed() {
    }

    /** Creates the sample event and returns its id. */
    public static String seed(EventRepository repository, VenueCatalog venues) {
        Event e = new Event(EVENT_NAME, "conference", START, END, 120, 8000, "Toronto");
        venues.findById("TO-007").ifPresent(e::setVenue); // York University Event Hall (also sets its rooms)

        Speaker chen = e.addSpeaker(new Speaker(null, "Dr. Ada Chen", "Responsible AI in practice", "ada.chen@example.org",
                List.of(new TimeWindow(at(9, 0), at(12, 0)))));
        Speaker patel = e.addSpeaker(new Speaker(null, "Sam Patel", "Hands-on LLM agents", "sam.patel@example.org",
                List.of(new TimeWindow(at(13, 0), at(17, 0)))));

        add(e, "Registration and coffee", AgendaItemType.BREAK, at(9, 0), at(9, 30), "Main Hall", null);
        add(e, "Opening keynote: Responsible AI in practice", AgendaItemType.KEYNOTE, at(9, 30), at(10, 30), "Main Hall", chen.id());
        add(e, "Student lightning talks", AgendaItemType.SESSION, at(10, 45), at(12, 0), "Main Hall", null);
        add(e, "Lunch", AgendaItemType.MEAL, at(12, 0), at(13, 0), "Main Hall", null);
        add(e, "Workshop: Hands-on LLM agents", AgendaItemType.WORKSHOP, at(13, 0), at(15, 0), "Seminar 1", patel.id());
        add(e, "Closing networking", AgendaItemType.NETWORKING, at(15, 30), at(17, 0), "Main Hall", null);

        e.addAttendee(new Attendee(null, "Priya Shah", "priya.shah@example.org", Attendee.Role.GUEST,
                List.of("vegetarian"), "", Attendee.Rsvp.ACCEPTED));
        e.addAttendee(new Attendee(null, "Liam Wong", "liam.wong@example.org", Attendee.Role.GUEST,
                List.of(), "wheelchair user", Attendee.Rsvp.ACCEPTED));
        e.addAttendee(new Attendee(null, "Noor Haddad", "noor.haddad@example.org", Attendee.Role.VIP,
                List.of("halal"), "", Attendee.Rsvp.TENTATIVE));
        e.addAttendee(new Attendee(null, "Ethan Brooks", "ethan.brooks@example.org", Attendee.Role.STAFF,
                List.of("gluten-free"), "", Attendee.Rsvp.INVITED));
        e.addNote("Parking: free visitor parking in the Student Services garage; TTC Line 1 to York University station.");
        e.addNote("The venue is step-free with an accessible washroom on the ground floor.");
        e.transition(LifecycleAction.START_PLANNING); // PLANNING: editable, and invitations may be drafted
        repository.save(e);
        return e.id();
    }

    private static void add(Event e, String title, AgendaItemType type, LocalDateTime start, LocalDateTime end,
                            String room, String speakerId) {
        int audience = "Seminar 1".equals(room) ? 40 : 120; // the workshop room seats 45
        e.agenda().add(new AgendaItem(null, title, type, start, end, room, speakerId, audience));
    }

    private static LocalDateTime at(int hour, int minute) {
        return START.withHour(hour).withMinute(minute);
    }
}
