package io.hyperfoil.clustering;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import io.hyperfoil.api.config.Benchmark;
import io.hyperfoil.api.config.BenchmarkBuilder;
import io.hyperfoil.api.config.Phase;
import io.hyperfoil.api.config.StartTimeSource;
import io.hyperfoil.api.session.Session;
import io.hyperfoil.api.statistics.SessionStatistics;
import io.hyperfoil.api.statistics.Statistics;
import io.hyperfoil.clustering.messenger.IncomingMessage;
import io.hyperfoil.clustering.messenger.Messenger;
import io.hyperfoil.clustering.messenger.RemoteFailureException;
import io.hyperfoil.clustering.messenger.Subscription;
import io.hyperfoil.core.builders.StepCatalog;
import io.hyperfoil.core.util.CountDown;
import io.vertx.core.Future;
import io.vertx.core.Promise;

/**
 * A statistics exchange that fails only asynchronously - a reply timeout, nobody listening on the
 * address, or the controller rejecting the message - is reported solely through the returned future;
 * the wire-failure handler is never invoked. The run must be aborted all the same: statistics that were
 * not recorded invalidate the results. Every request site must abort: the periodic statistics, the
 * statistics terminator and the stats-complete notice. A confirmed exchange must not abort.
 */
public class RequestStatsSenderTest {
   private static final long START_TIME = 1710774000000L;

   @Test
   public void aFailedStatsReplyMustAbortTheRun() {
      List<Aborted> aborted = new ArrayList<>();
      ReplyMessenger messenger = new ReplyMessenger();
      Benchmark benchmark = benchmark("main");
      RequestStatsSender sender = sender(benchmark, messenger, aborted);
      recordOneRequest(sender, phase(benchmark, "main"));

      AtomicBoolean completed = new AtomicBoolean();
      CountDown countDown = new CountDown(ar -> completed.set(true), 1);
      sender.send(countDown);
      sender.sendPhaseComplete(phase(benchmark, "main"), countDown);

      assertEquals(3, messenger.pending.size(),
            "the periodic statistics, the terminator and the stats-complete notice");
      assertTrue(aborted.isEmpty(), "an exchange must not abort before its reply settles");

      // Only the periodic statistics and the terminator are counted; the stats-complete notice is not.
      // The countdown below releases the test's initial hold while both replies are still in flight,
      // so the count must stay open until every counted reply has decremented it.
      countDown.countDown();
      assertFalse(completed.get(), "the count must stay open while counted replies are in flight");

      RemoteFailureException rejection = new RemoteFailureException("statistics rejected");
      messenger.failPending(rejection);

      assertEquals(List.of(
            new Aborted("statistics for main/0/requests", rejection),
            new Aborted("the statistics terminator for phase main", rejection),
            new Aborted("the stats-complete notice for phase main", rejection)),
            aborted);
      assertTrue(completed.get(), "settling all counted replies must close the count");
   }

   @Test
   public void aConfirmedStatsExchangeMustNotAbortTheRun() {
      List<Aborted> aborted = new ArrayList<>();
      ReplyMessenger messenger = new ReplyMessenger();
      Benchmark benchmark = benchmark("main");
      RequestStatsSender sender = sender(benchmark, messenger, aborted);
      recordOneRequest(sender, phase(benchmark, "main"));

      AtomicBoolean completed = new AtomicBoolean();
      CountDown countDown = new CountDown(ar -> completed.set(true), 1);
      sender.send(countDown);
      sender.sendPhaseComplete(phase(benchmark, "main"), countDown);

      assertEquals(3, messenger.pending.size());
      countDown.countDown();
      assertFalse(completed.get(), "the count must stay open while counted replies are in flight");

      messenger.completePending("OK");

      assertTrue(aborted.isEmpty(), "a confirmed exchange must not abort the run");
      assertTrue(completed.get(), "settling all counted replies must close the count");
   }

   @Test
   public void aFailedStatsCompleteForEveryPhaseMustAbortTheRun() {
      List<Aborted> aborted = new ArrayList<>();
      ReplyMessenger messenger = new ReplyMessenger();
      Benchmark benchmark = benchmark("main", "second");
      RequestStatsSender sender = sender(benchmark, messenger, aborted);
      // Only main has recorded statistics, so only main gets a terminator. The stats-complete notice
      // goes to every phase.
      recordOneRequest(sender, phase(benchmark, "main"));

      sender.sendPhaseComplete(null, new CountDown(ar -> {
      }, 1));

      assertEquals(3, messenger.pending.size(), "the terminator for main and the notice for both phases");
      RemoteFailureException rejection = new RemoteFailureException("statistics rejected");
      messenger.failPending(rejection);

      assertEquals(List.of(
            new Aborted("the statistics terminator for phase main", rejection),
            new Aborted("the stats-complete notice for phase main", rejection),
            new Aborted("the stats-complete notice for phase second", rejection)),
            aborted);
   }

   /** An abort as the sender reports it: the exchange that failed and the cause from the failed reply. */
   private record Aborted(String what, Throwable cause) {
   }

   /** A benchmark with the given phases, each running one user for a short time. */
   private static Benchmark benchmark(String... phaseNames) {
      BenchmarkBuilder builder = BenchmarkBuilder.builder().name("request-stats-sender");
      for (String phaseName : phaseNames) {
         builder.addPhase(phaseName).always(1).duration(1000)
               .scenario()
               .initialSequence("sequence")
               .step(StepCatalog.SC).thinkTime(1, TimeUnit.MILLISECONDS)
               .endStep()
               .endSequence();
      }
      return builder.build();
   }

   private static Phase phase(Benchmark benchmark, String name) {
      return benchmark.phases().stream().filter(p -> p.name().equals(name)).findFirst().orElseThrow();
   }

   private static RequestStatsSender sender(Benchmark benchmark, Messenger messenger, List<Aborted> aborted) {
      return new RequestStatsSender(benchmark, messenger, "agent-0", "0000",
            (what, cause) -> aborted.add(new Aborted(what, cause)));
   }

   /** Records one request so the senders below have statistics to carry. */
   private static void recordOneRequest(RequestStatsSender sender, Phase phase) {
      SessionStatistics sessionStats = new SessionStatistics();
      Statistics statistics = sessionStats.getOrCreate(phase, 0, "requests", START_TIME);
      statistics.incrementRequests(FIXED_START_TIME, null);
      statistics.end(START_TIME);
      sender.accept(sessionStats);
   }

   private static final StartTimeSource FIXED_START_TIME = new StartTimeSource() {
      @Override
      public long getStartTimestampMillis(Session session) {
         return START_TIME;
      }

      @Override
      public long getStartTimestampNanos(Session session) {
         return 0;
      }

      @Override
      public long getFiredTimestampMillis(Session session) {
         return START_TIME;
      }

      @Override
      public void setFiredTimestampMillis(Session session) {
      }
   };

   /**
    * Hands out one promise per request and settles nothing on its own, so the sender attaches its
    * handlers to futures that are still pending - the shape of an asynchronous reply failure. The test
    * settles the replies; the wire-failure handler is never invoked.
    */
   private static final class ReplyMessenger implements Messenger {
      private final List<Promise<String>> pending = new ArrayList<>();

      void failPending(Throwable cause) {
         pending.forEach(promise -> promise.fail(cause));
      }

      void completePending(String reply) {
         pending.forEach(promise -> promise.complete(reply));
      }

      @Override
      public void send(String address, Object message, Consumer<Throwable> onFailure) {
         throw new UnsupportedOperationException();
      }

      @Override
      public void publish(String address, Object message, Consumer<Throwable> onFailure) {
         throw new UnsupportedOperationException();
      }

      @Override
      @SuppressWarnings("unchecked")
      public <T> Future<T> request(String address, Object message, Consumer<Throwable> onFailure) {
         Promise<String> promise = Promise.promise();
         pending.add(promise);
         return (Future<T>) promise.future();
      }

      @Override
      public <T> Future<T> request(String address, Object message, long timeoutMs, Consumer<Throwable> onFailure) {
         return request(address, message, onFailure);
      }

      @Override
      public Subscription onMessage(String address, Consumer<IncomingMessage> handler) {
         throw new UnsupportedOperationException();
      }

      @Override
      public void onNodeLeft(Consumer<String> handler) {
         throw new UnsupportedOperationException();
      }

      @Override
      public String nodeId() {
         return "test";
      }

      @Override
      public boolean canReach(String nodeId) {
         return false;
      }
   }
}
