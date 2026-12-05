package peerdrive.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import peerdrive.clock.Ordering;
import peerdrive.clock.VectorClock;
import peerdrive.events.EventKind;
import peerdrive.events.EventMark;
import peerdrive.events.EventRecord;
import peerdrive.sim.SimConfig;
import peerdrive.sim.SimulationResult;
import peerdrive.sim.Simulator;

class ChronogramModelTest {

    private static SimulationResult run;

    @BeforeAll
    static void simulate() throws InterruptedException {
        run = new Simulator(new SimConfig(3, 10, 2, 5, 60, 20, 50, 42)).run();
    }

    private static ChronogramModel model() {
        ChronogramModel model = new ChronogramModel(3);
        model.addAll(run.events());
        return model;
    }

    @Test
    void everyDeliveredMessageIsOneArrowFromItsSendToItsReceive() {
        ChronogramModel model = model();
        long receives = run.events().stream().filter(e -> e.kind() == EventKind.RECEIVE).count();
        assertEquals(receives, model.arrows().size());
        assertEquals(0, model.inFlight(), "the run is over: every message was delivered");
        for (ChronogramModel.Arrow arrow : model.arrows()) {
            assertSame(EventKind.SEND, arrow.send().kind());
            assertTrue(arrow.send().messages().contains(arrow.message()));
            assertEquals(arrow.message().id(), arrow.receive().message().id());
        }
    }

    @Test
    void arrowsPointRightInBothLayouts() {
        ChronogramModel model = model();
        for (ChronogramModel.Layout layout : ChronogramModel.Layout.values()) {
            for (ChronogramModel.Arrow arrow : model.arrows()) {
                assertTrue(model.column(arrow.send(), layout) < model.column(arrow.receive(), layout),
                        layout + ": " + arrow.send().name() + " -> " + arrow.receive().name());
            }
        }
        assertEquals(run.events().size(), model.columns(ChronogramModel.Layout.OBSERVED));
        assertEquals(run.events().stream().mapToInt(EventRecord::lamport).max().orElse(0),
                model.columns(ChronogramModel.Layout.LAMPORT));
    }

    @Test
    void criticalSectionsAndWaitingPeriodsAreClosedAndMatchTheEntries() {
        ChronogramModel model = model();
        List<ChronogramModel.Period> cs = model.periods().stream()
                .filter(p -> p.kind() == ChronogramModel.PeriodKind.CRITICAL_SECTION).toList();
        List<ChronogramModel.Period> waiting = model.periods().stream()
                .filter(p -> p.kind() == ChronogramModel.PeriodKind.WAITING).toList();
        assertEquals(run.mutex().entries(), cs.size());
        assertEquals(run.mutex().requests(), waiting.size());
        for (ChronogramModel.Period p : model.periods()) {
            assertNotNull(p.end(), "every period is closed at the end of the run");
            assertEquals(p.process(), p.start().process());
            assertEquals(p.process(), p.end().process());
            assertTrue(p.start().index() < p.end().index());
        }
        for (ChronogramModel.Period p : cs) {
            assertEquals(EventMark.CS_ENTER, p.start().mark());
            assertEquals(EventMark.CS_EXIT, p.end().mark());
            assertEquals("cs", p.resource());
        }
    }

    @Test
    void criticalSectionsNeverOverlapInCausalOrder() {
        // Safety seen on the drawing: for two critical sections, one EXIT happened before the other ENTER.
        List<ChronogramModel.Period> cs = model().periods().stream()
                .filter(p -> p.kind() == ChronogramModel.PeriodKind.CRITICAL_SECTION).toList();
        for (int i = 0; i < cs.size(); i++) {
            for (int j = i + 1; j < cs.size(); j++) {
                ChronogramModel.Period a = cs.get(i);
                ChronogramModel.Period b = cs.get(j);
                boolean ordered = VectorClock.compare(a.end().vector(), b.start().vector()) == Ordering.BEFORE
                        || VectorClock.compare(b.end().vector(), a.start().vector()) == Ordering.BEFORE;
                assertTrue(ordered, "critical sections starting at " + a.start().name() + " and "
                        + b.start().name() + " are not causally ordered");
            }
        }
    }

    @Test
    void relationCountsCoverEveryEvent() {
        ChronogramModel model = model();
        EventRecord selected = run.events().get(run.events().size() / 2);
        Map<Ordering, Integer> counts = model.relationCounts(selected);
        assertEquals(1, counts.get(Ordering.EQUAL));
        assertEquals(run.events().size(), counts.values().stream().mapToInt(Integer::intValue).sum());
        for (EventRecord e : run.events()) {
            if (e.process().equals(selected.process()) && e != selected) {
                // Events of one process are totally ordered.
                assertEquals(e.index() < selected.index() ? Ordering.BEFORE : Ordering.AFTER,
                        ChronogramModel.relation(e, selected));
            }
        }
    }

    @Test
    void rowsFollowProcessIds() {
        ChronogramModel model = model();
        assertEquals(3, model.processes().size());
        for (int i = 0; i < 3; i++) {
            assertEquals(i, model.row(model.processes().get(i)));
        }
    }

    @Test
    void panelRendersWithoutAScreen() {
        System.setProperty("java.awt.headless", "true");
        ChronogramPanel panel = new ChronogramPanel();
        panel.setModel(model());
        for (ChronogramPanel.Labels labels : ChronogramPanel.Labels.values()) {
            panel.setLabels(labels);
            for (ChronogramModel.Layout layout : ChronogramModel.Layout.values()) {
                panel.setLayoutMode(layout);
                BufferedImage image = panel.toImage();
                assertEquals(panel.getPreferredSize().width, image.getWidth());
                assertTrue(image.getHeight() > 200);
            }
        }
        panel.select(run.events().get(5));
        assertNotNull(panel.toImage());
    }

    @Test
    void lockStatesAreShownInPlainWords() {
        assertEquals("requested at (12,2), waiting for a REPLY from [P1, P3]",
                PeerWindow.friendlyLock("REQUESTING (request (12,2), waiting for [P1, P3])"));
        assertEquals("held by me, deferred REPLY to [P2]", PeerWindow.friendlyLock("CRITICAL_SECTION, deferred [P2]"));
        assertEquals("free, deferred REPLY to [P2]", PeerWindow.friendlyLock("NOT_REQUESTING, deferred [P2]"));
        assertEquals("", PeerWindow.friendlyLock(null));
    }
}
