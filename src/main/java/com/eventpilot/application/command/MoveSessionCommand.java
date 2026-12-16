package com.eventpilot.application.command;

import com.eventpilot.domain.AgendaItem;
import com.eventpilot.domain.Event;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Moves an agenda item to a new time and optionally a new room and a new expected audience
 * (F05, F06, F12). The audience matters for "move the workshop to Seminar 2 with 50 people":
 * the room-capacity check needs the new head count, not the old one.
 */
public class MoveSessionCommand implements EventCommand {

    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm");

    private String itemId;
    private String title;
    private LocalDateTime newStart;
    private LocalDateTime newEnd;
    private String newRoom;
    private Integer newAudience;
    private LocalDateTime oldStart;
    private LocalDateTime oldEnd;
    private String oldRoom;
    private Integer oldAudience;

    private MoveSessionCommand() {
    }

    public MoveSessionCommand(String itemId, String title, LocalDateTime newStart, LocalDateTime newEnd, String newRoom) {
        this(itemId, title, newStart, newEnd, newRoom, null);
    }

    public MoveSessionCommand(String itemId, String title, LocalDateTime newStart, LocalDateTime newEnd, String newRoom,
                              Integer newAudience) {
        if (newStart == null || newEnd == null || !newEnd.isAfter(newStart)) {
            throw new IllegalArgumentException("new end must be after new start");
        }
        if (newAudience != null && newAudience < 0) {
            throw new IllegalArgumentException("expected audience cannot be negative");
        }
        this.itemId = itemId;
        this.title = title;
        this.newStart = newStart;
        this.newEnd = newEnd;
        this.newRoom = newRoom;
        this.newAudience = newAudience;
    }

    @Override
    public void execute(Event event) {
        AgendaItem item = event.agenda().require(itemId);
        oldStart = item.start();
        oldEnd = item.end();
        oldRoom = item.room();
        oldAudience = item.expectedAudience();
        item.reschedule(newStart, newEnd);
        if (newRoom != null) {
            item.moveToRoom(newRoom);
        }
        if (newAudience != null) {
            item.changeExpectedAudience(newAudience);
        }
    }

    @Override
    public void undo(Event event) {
        AgendaItem item = event.agenda().require(itemId);
        item.reschedule(oldStart, oldEnd);
        item.moveToRoom(oldRoom);
        if (oldAudience != null) {
            item.changeExpectedAudience(oldAudience);
        }
    }

    public String itemId() { return itemId; }
    public LocalDateTime newStart() { return newStart; }
    public LocalDateTime newEnd() { return newEnd; }
    public String newRoom() { return newRoom; }
    public Integer newAudience() { return newAudience; }

    @Override
    public String describe() {
        return "Move \"" + title + "\" (" + itemId + ") to " + newStart.format(HM) + "-" + newEnd.format(HM)
                + (newRoom == null ? "" : " in " + newRoom)
                + (newAudience == null ? "" : " for " + newAudience + " people");
    }
}
