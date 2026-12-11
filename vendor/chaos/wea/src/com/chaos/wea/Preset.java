package com.chaos.wea;

/**
 * Common message identifiers (3GPP TS 23.041 9.4.1.2.2). The CellBroadcastReceiver decides
 * per-channel whether and how to alert (carrier config + its own settings), so e.g. the
 * Required Monthly Test and Exercise channels only show with test alerts enabled.
 */
enum Preset {
    PRESIDENTIAL("CMAS Presidential", 4370, "Presidential Alert TEST from ChaOS. No action required."),
    EXTREME("CMAS Extreme (Immediate/Observed)", 4371, "Extreme Alert TEST from ChaOS. No action required."),
    SEVERE("CMAS Severe (Immediate/Likely)", 4374, "Severe Alert TEST from ChaOS. No action required."),
    AMBER("CMAS AMBER", 4379, "AMBER Alert TEST from ChaOS. No action required."),
    RMT("CMAS Required Monthly Test", 4380, "Required Monthly Test from ChaOS."),
    EXERCISE("CMAS Exercise", 4381, "Exercise TEST from ChaOS."),
    OPERATOR("CMAS Operator Defined", 4382, "Operator defined TEST from ChaOS."),
    PUBLIC_SAFETY("CMAS Public Safety", 4396, "Public Safety TEST from ChaOS."),
    STATE_LOCAL_TEST("CMAS State/Local Test", 4398, "State/Local TEST from ChaOS."),
    ETWS_EARTHQUAKE("ETWS Earthquake", 4352, "Earthquake warning TEST from ChaOS."),
    ETWS_TSUNAMI("ETWS Tsunami", 4353, "Tsunami warning TEST from ChaOS."),
    ETWS_BOTH("ETWS Earthquake + Tsunami", 4354, "Earthquake and tsunami TEST from ChaOS."),
    ETWS_TEST("ETWS Test", 4355, "ETWS test message from ChaOS."),
    ETWS_OTHER("ETWS Other Emergency", 4356, "Other emergency TEST from ChaOS."),
    CUSTOM("Custom channel", 0, "Cell broadcast TEST from ChaOS.");

    final String label;
    final int messageId;
    final String defaultBody;

    Preset(String label, int messageId, String defaultBody) {
        this.label = label;
        this.messageId = messageId;
        this.defaultBody = defaultBody;
    }

    boolean isEtws() {
        return (messageId & 0xfff8) == 0x1100;
    }

    @Override
    public String toString() {
        return messageId == 0 ? label : label + " (" + messageId + ")";
    }
}
