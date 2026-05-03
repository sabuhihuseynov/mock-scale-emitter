package org.example;

import com.fazecast.jSerialComm.SerialPort;
import java.nio.charset.StandardCharsets;
import java.util.Random;

/**
 * MockScaleEmitter — realistic weighbridge simulation.
 * <p>
 * Each weighing cycle:
 * 1. APPROACH  — 3-6 unstable (US) packets with random fluctuations near the target weight
 * 2. SETTLE    — exactly ONE stable (ST) packet at the exact target weight
 * 3. DEPARTURE — 2-4 unstable packets as the weight drops away
 * 4. REST      — 1-2 stable zero packets (empty platform)
 * <p>
 * Occasionally (≈1 in 8 cycles) an overload (OL) packet is injected
 * before the stable reading to simulate the truck being over capacity.
 * <p>
 * Packet type is chosen by uncommenting one buildPacket_* line in weighingCycle().
 *
 * TYPE 5 note:
 * The Tunaylar Load Line 2 device only pushes confirmed-stable frames — there is
 * no US/OL concept in that protocol.  weighingCycle_TYPE5() therefore simulates
 * the "settling" effect by sending a rapid ramp of stable readings that converge
 * on the target, followed by the definitive stable reading, a declining departure
 * ramp, and finally rest-zero packets.  Inter-packet delay is shorter (100 ms)
 * to reflect the device's continuous burst behaviour.
 */
public class MockScaleEmitter {

    static final String PORT     = "CNCA0";
    static final int    BAUD     = 9600;
    static final long   DELAY_MS = 200;   // ms between CAS packets  — matches real poll interval
    static final long   TYPE5_DELAY_MS = 100; // ms between TYPE5 packets — burst device

    // Test weights in grams — realistic truck loads
    static final int[] TEST_WEIGHTS = {
            15_000,   // 15 kg
            28_500,   // 28.5 kg
            5_750,   //  5.75 kg
            42_000,   // 42 kg
            99_999,   // 99.999 kg — near limit
            33_333,   // 33.333 kg
            8_100,   //  8.1 kg
    };

    static final Random RNG = new Random();

    // ── Entry point ──────────────────────────────────────────────────────────

    public static void main(String[] args) throws Exception {

        SerialPort[] ports = SerialPort.getCommPorts();
        System.out.println("Available ports:");
        for (SerialPort p : ports) {
            System.out.printf("  %-10s — %s%n", p.getSystemPortName(), p.getDescriptivePortName());
        }

        SerialPort port = SerialPort.getCommPort(PORT);
        port.setBaudRate(BAUD);
        port.setNumDataBits(8);
        port.setParity(SerialPort.NO_PARITY);
        port.setNumStopBits(SerialPort.ONE_STOP_BIT);
        port.setComPortTimeouts(SerialPort.TIMEOUT_NONBLOCKING, 0, 0);

        if (!port.openPort()) {
            System.err.println("Cannot open " + PORT);
            System.exit(1);
        }

        System.out.printf("Emitting on %s at %d baud — Ctrl+C to stop%n%n", PORT, BAUD);

        int cycle = 0;
        while (true) {
            int targetGrams = TEST_WEIGHTS[cycle % TEST_WEIGHTS.length];

            // ── Switch the line below to choose protocol ──────────────────
//            weighingCycle(port, targetGrams, ++cycle);          // CAS V1/V2
             weighingCycle_TYPE5(port, targetGrams, ++cycle);  // TYPE 5
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // CAS V1 / V2 — weighing cycle
    // ════════════════════════════════════════════════════════════════════════

    /**
     * Simulates one complete truck weighing event using CAS NT-500 packets.
     *
     * @param port        open serial port to write to
     * @param targetGrams the "true" weight this vehicle will settle at
     * @param cycleNum    for console logging
     */
    static void weighingCycle(SerialPort port, int targetGrams, int cycleNum) throws InterruptedException {

        System.out.printf("=== CAS Cycle #%d  target=%.3f kg ===%n", cycleNum, targetGrams / 1000.0);

        // ── Occasional overload event (before the load settles) ──────────────
        boolean doOverload = (RNG.nextInt(8) == 0);
        if (doOverload) {
            int approachCount = 2 + RNG.nextInt(2);
            for (int i = 0; i < approachCount; i++) {
                int fluctuated = targetGrams + RNG.nextInt(5_000) - 2_500;
                emit(port, buildPacket_CAS_Unstable_Gross(fluctuated), "UNSTABLE (pre-OL)", fluctuated, DELAY_MS);
            }
            emit(port, buildPacket_CAS_Overload(), "OVERLOAD", -1, DELAY_MS);
            // After overload the truck backs off — fall through to rest, skip stable
            restPhase_CAS(port);
            return;
        }

        // ── 1. APPROACH — unstable fluctuations as vehicle rolls onto platform ─
        int approachCount = 3 + RNG.nextInt(4);   // 3..6 packets
        for (int i = 0; i < approachCount; i++) {
            // Fluctuation narrows as we get closer to settling
            int window = (int) (targetGrams * 0.15 * (1.0 - (double) i / approachCount));
            int fluctuated = targetGrams + RNG.nextInt(Math.max(window, 100)) - window / 2;
            emit(port, buildPacket_CAS_Unstable_Gross(fluctuated), "UNSTABLE", fluctuated, DELAY_MS);
        }

        // ── 2. SETTLE — exactly ONE stable packet ─────────────────────────────
        //    Uncomment the variant you want to test:
        emit(port, buildPacket_CAS_Stable_Gross(targetGrams), "STABLE  gross", targetGrams, DELAY_MS);
        emit(port, buildPacket_CAS_Stable_Net(targetGrams),   "STABLE  net",   targetGrams, DELAY_MS);
        // emit(port, buildPacket_CAS_Hold(targetGrams),       "STABLE  hold",  targetGrams, DELAY_MS);

        // ── 3. DEPARTURE — unstable as vehicle drives off ─────────────────────
        int departCount = 2 + RNG.nextInt(3);   // 2..4 packets
        for (int i = 0; i < departCount; i++) {
            // Weight drops roughly linearly toward zero
            double fraction = 1.0 - (double) (i + 1) / departCount;
            int dropping = (int) (targetGrams * fraction) + RNG.nextInt(500) - 250;
            dropping = Math.max(dropping, 0);
            emit(port, buildPacket_CAS_Unstable_Gross(dropping), "UNSTABLE (depart)", dropping, DELAY_MS);
        }

        // ── 4. REST — stable zero (empty platform) ───────────────────────────
        restPhase_CAS(port);

        System.out.println();
    }

    /**
     * Sends 1-2 stable zero CAS packets — platform is empty between trucks.
     */
    static void restPhase_CAS(SerialPort port) throws InterruptedException {
        int restCount = 1 + RNG.nextInt(2);
        for (int i = 0; i < restCount; i++) {
            emit(port, buildPacket_CAS_Zero(), "STABLE  zero", 0, DELAY_MS);
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // TYPE 5 — weighing cycle
    // ════════════════════════════════════════════════════════════════════════

    /**
     * Simulates one complete truck weighing event using TYPE 5 STX-framed packets.
     * <p>
     * Because the Tunaylar Load Line 2 device only transmits confirmed-stable
     * readings (it holds until the load is stable before sending), there is no
     * US/OL packet type in this format.  The "movement" effect is approximated
     * by a rapid ramp of stable readings:
     * <ul>
     *   <li>APPROACH  — 4-7 stable packets whose values converge on the target</li>
     *   <li>SETTLE    — 2-3 identical packets at the exact target weight
     *                   (device holds the same value while operator reads display)</li>
     *   <li>DEPARTURE — 3-5 declining stable packets as the load is removed</li>
     *   <li>REST      — 1-2 zero packets (empty platform)</li>
     * </ul>
     * Overload is not simulated: TYPE 5 has no overload field.
     *
     * @param port        open serial port to write to
     * @param targetGrams the "true" settled weight in grams (max 999 999 g = 999.999 kg)
     * @param cycleNum    for console logging
     */
    static void weighingCycle_TYPE5(SerialPort port, int targetGrams, int cycleNum)
            throws InterruptedException {

        // TYPE 5 encodes weight as a plain integer gram count in 6 ASCII digits.
        // Clamp to the field maximum so we never produce malformed frames.
        final int MAX_GRAMS = 999_999;
        targetGrams = Math.min(targetGrams, MAX_GRAMS);

        System.out.printf("=== TYPE5 Cycle #%d  target=%.3f kg ===%n",
                cycleNum, targetGrams / 1000.0);

        // ── 1. APPROACH — converging stable readings ──────────────────────────
        // Start at ~40 % of target and ramp toward it; add a small random jitter
        // on each step to mimic the ADC update rate of the device.
        int approachCount = 4 + RNG.nextInt(4);   // 4..7 packets
        for (int i = 0; i < approachCount; i++) {
            // Progress 0.0 → ~0.9  (never fully reaches target in approach phase)
            double progress = (double) (i + 1) / (approachCount + 1);
            int base    = (int) (targetGrams * (0.4 + 0.5 * progress));
            int jitter  = RNG.nextInt(Math.max((int) (targetGrams * 0.03), 10)) - (int) (targetGrams * 0.015);
            int reading = Math.max(0, Math.min(base + jitter, MAX_GRAMS));
            emit(port, buildPacket_TYPE5_Stable(reading), "TYPE5 approach", reading, TYPE5_DELAY_MS);
        }

        // ── 2. SETTLE — repeat the exact target weight 2-3 times ─────────────
        // The device holds the display value stable while the operator notes it.
        int settleCount = 2 + RNG.nextInt(2);   // 2..3 packets
        for (int i = 0; i < settleCount; i++) {
            emit(port, buildPacket_TYPE5_Stable(targetGrams), "TYPE5 STABLE", targetGrams, TYPE5_DELAY_MS);
        }

        // ── 3. DEPARTURE — declining readings as load is removed ──────────────
        int departCount = 3 + RNG.nextInt(3);   // 3..5 packets
        for (int i = 0; i < departCount; i++) {
            // Drops from ~90 % of target linearly to near zero
            double fraction = (1.0 - (double) (i + 1) / departCount) * 0.9;
            int dropping = (int) (targetGrams * fraction)
                    + RNG.nextInt(Math.max((int) (targetGrams * 0.02), 5))
                    - (int) (targetGrams * 0.01);
            dropping = Math.max(0, Math.min(dropping, MAX_GRAMS));
            emit(port, buildPacket_TYPE5_Stable(dropping), "TYPE5 depart", dropping, TYPE5_DELAY_MS);
        }

        // ── 4. REST — zero packets (empty platform) ───────────────────────────
        restPhase_TYPE5(port);

        System.out.println();
    }

    /**
     * Sends 1-2 TYPE 5 zero packets — platform is empty between loads.
     */
    static void restPhase_TYPE5(SerialPort port) throws InterruptedException {
        int restCount = 1 + RNG.nextInt(2);
        for (int i = 0; i < restCount; i++) {
            emit(port, buildPacket_TYPE5_Zero(), "TYPE5 zero", 0, TYPE5_DELAY_MS);
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // Shared emit helper
    // ════════════════════════════════════════════════════════════════════════

    /**
     * Writes one packet to the port and logs it.
     *
     * @param delayMs inter-packet delay — use DELAY_MS for CAS, TYPE5_DELAY_MS for TYPE 5
     */
    static void emit(SerialPort port, byte[] packet, String label, int grams, long delayMs)
            throws InterruptedException {
        port.writeBytes(packet, packet.length);
        if (grams >= 0) {
            System.out.printf("  %-24s  %7.3f kg%n", label, grams / 1000.0);
        } else {
            System.out.printf("  %-24s%n", label);
        }
        Thread.sleep(delayMs);
    }

    // ════════════════════════════════════════════════════════════════════════
    // CAS V1 / V2  — 20-char ASCII line + CR + LF
    // ════════════════════════════════════════════════════════════════════════

    /** Stable gross weight — ST,GS — lamp 0x80 (stable) */
    static byte[] buildPacket_CAS_Stable_Gross(int weightGrams) {
        double kg = weightGrams / 1000.0;
        String line = String.format("ST,GS, %c,%8.3fkg!", 0x80, kg);
        return casPacket(line);
    }

    /** Unstable gross weight — US,GS — lamp 0x00 (no stable bit) */
    static byte[] buildPacket_CAS_Unstable_Gross(int weightGrams) {
        double kg = weightGrams / 1000.0;
        String line = String.format("US,GS, %c,%8.3fkg!", 0x00, kg);
        return casPacket(line);
    }

    /** Overload — OL,GS — weight field undefined */
    static byte[] buildPacket_CAS_Overload() {
        String line = String.format("OL,GS, %c,%8.3fkg!", 0x00, 0.0);
        return casPacket(line);
    }

    /** Stable net weight (tare applied) — ST,NT — lamp 0x84 (stable + net) */
    static byte[] buildPacket_CAS_Stable_Net(int weightGrams) {
        double kg = weightGrams / 1000.0;
        String line = String.format("ST,NT, %c,%8.3fkg!", 0x84, kg);
        return casPacket(line);
    }

    /** Zero — empty platform — ST,GS — lamp 0x81 (stable + zero) */
    static byte[] buildPacket_CAS_Zero() {
        String line = String.format("ST,GS, %c,%8.3fkg!", 0x81, 0.0);
        return casPacket(line);
    }

    /** Tare active — ST,NT — lamp 0x82 (stable + tare) */
    static byte[] buildPacket_CAS_Tare(int weightGrams) {
        double kg = weightGrams / 1000.0;
        String line = String.format("ST,NT, %c,%8.3fkg!", 0x82, kg);
        return casPacket(line);
    }

    /** Hold — weight locked on display — ST,GS — lamp 0xC0 (stable + hold) */
    static byte[] buildPacket_CAS_Hold(int weightGrams) {
        double kg = weightGrams / 1000.0;
        String line = String.format("ST,GS, %c,%8.3fkg!", 0xC0, kg);
        return casPacket(line);
    }

    private static byte[] casPacket(String line) {
        byte[] b      = line.getBytes(StandardCharsets.ISO_8859_1);
        byte[] packet = new byte[b.length + 2];
        System.arraycopy(b, 0, packet, 0, b.length);
        packet[b.length]     = 0x0D;  // CR
        packet[b.length + 1] = 0x0A;  // LF
        return packet;
    }

    // ════════════════════════════════════════════════════════════════════════
    // TYPE 5 — 21-byte STX-framed burst (Tunaylar Load Line 2)
    // ════════════════════════════════════════════════════════════════════════

    /**
     * Normal stable reading.
     * Frame layout: STX | "!10 " | 6-digit grams | " 000000" | CR
     * Weight is encoded as raw grams, zero-padded to 6 digits (max 999 999).
     */
    static byte[] buildPacket_TYPE5_Stable(int weightGrams) {
        // Clamp defensively — caller should already clamp, but belt-and-suspenders.
        weightGrams = Math.max(0, Math.min(weightGrams, 999_999));
        String inner = String.format("!10 %06d 00000000", weightGrams);
        return type5Packet(inner);
    }

    /** Zero reading — empty platform. */
    static byte[] buildPacket_TYPE5_Zero() {
        return buildPacket_TYPE5_Stable(0);
    }

    private static byte[] type5Packet(String inner) {
        byte[] b      = inner.getBytes();
        byte[] packet = new byte[b.length + 2];
        packet[0] = 0x02;                          // STX
        System.arraycopy(b, 0, packet, 1, b.length);
        packet[b.length + 1] = 0x0D;              // CR
        return packet;
    }
}