package org.emrick.project;

public interface RequestCompleteListener {
    /** The server finished sending unit id its show (the unit may still fail to read or save it). */
    void onRequestComplete(int id);

    /**
     * D6: unit id reported after its download (firmware F11): complete means it saved all packets
     * under this token; otherwise the download was cut short and it will retry on a resend.
     */
    default void onUnitReport(int id, long token, int packets, boolean complete) {
    }
}
