package dev.obdgarage.engine;

import java.util.HashSet;
import java.util.Set;

/** The status light's rules. */
final class LinkStateTests {
    private LinkStateTests() {
    }

    static void register() {
        EngineTests.test("status light: every state has its own colour and label", () -> {
            Set<Integer> colors = new HashSet<>();
            Set<String> labels = new HashSet<>();
            for (LinkState s : LinkState.values()) {
                colors.add(s.color);
                labels.add(s.label);
            }
            EngineTests.equal(LinkState.values().length, colors.size(), "colours");
            EngineTests.equal(LinkState.values().length, labels.size(), "labels");
        });
        EngineTests.test("status light: connect, simulate, disconnect, fail", () -> {
            LinkState busy = LinkState.CONNECTING;
            EngineTests.equal(LinkState.CONNECTED, busy.after("connected", false, false), "real car");
            EngineTests.equal(LinkState.SIMULATION, busy.after("connected", true, false), "simulator");
            EngineTests.equal(LinkState.DISCONNECTED,
                    LinkState.CONNECTED.after("disconnected", false, true), "normal end");
            LinkState failed = busy.after("error", false, false);
            EngineTests.equal(LinkState.FAILURE, failed, "error");
            EngineTests.equal(LinkState.FAILURE, failed.after("disconnected", false, false),
                    "the failure stays visible");
            EngineTests.equal(LinkState.CONNECTING,
                    LinkState.FAILURE.after("reconnecting", false, true), "reconnect");
            EngineTests.equal(LinkState.CONNECTED,
                    LinkState.CONNECTED.after("sample", false, true), "data changes nothing");
            EngineTests.equal(LinkState.CONNECTED,
                    LinkState.CONNECTED.after("notice", false, true), "a refusal changes nothing");
        });
        EngineTests.test("status light: detect and adapter test do not look connected", () -> {
            EngineTests.equal(LinkState.NOT_CONNECTED,
                    LinkState.CONNECTING.after("identity", false, false), "first use");
            EngineTests.equal(LinkState.DISCONNECTED,
                    LinkState.CONNECTING.after("adapter", false, true), "after a session");
        });
        EngineTests.test("status light follows a real controller session", () -> {
            ControllerTests.Harness h = new ControllerTests.Harness();
            try {
                LinkState state = LinkState.CONNECTING;
                Controller.Connected info = h.connect("audi");
                state = state.after("connected", info.simulated, false);
                EngineTests.equal(LinkState.SIMULATION, state, "simulation");
                h.controller.disconnect();
                h.next("disconnected");
                EngineTests.equal(LinkState.DISCONNECTED, state.after("disconnected", false, true), "end");
            } finally {
                h.done();
            }
        });
    }
}
