package theatree;


import java.util.Random;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Theatre — a thread-safe seat booking simulation.
 *
 * Imagine a real theatre box office: multiple people (threads) rush in at the
 * same time trying to grab a seat. Some swap seats with a friend, some leave
 * early, and latecomers have to wait patiently in the queue until a seat opens
 * up. This class makes sure none of that chaos causes a double-booking or a
 * deadlock.
 */
public class Theatre {

    // The seating chart — true means the seat is empty and ready to be taken.
    private final boolean[] seats;

    // A running count of how many seats are still free.
    // We keep this separate so we don't have to scan the whole array every time
    // someone asks "is there anything left?"
    private int freeSeats;

    // Each seat gets its own personal lock.
    // This means two people booking different seats never block each other —
    // just like two cashiers serving different queues at the same time.
    private final ReentrantLock[] seatLocks;

    // One master lock that guards the shared freeSeats counter and the
    // "waiting room" condition below.
    private final ReentrantLock globalLock;

    // The waiting-room signal — when all seats are taken, late arrivals park
    // here and get woken up the moment someone walks out and frees a seat.
    private final Condition seatAvailable;

    // ── Constructor ──────────────────────────────────────────────────────────

    /**
     * Opens the theatre with {@code n} seats, all empty and ready to go.
     */
    public Theatre(int n) {
        seats     = new boolean[n];
        seatLocks = new ReentrantLock[n];

        // Set up a fresh lock for every individual seat
        for (int j = 0; j < n; j++) {
            seats[j]     = true;              // seat is available
            seatLocks[j] = new ReentrantLock();
        }

        freeSeats     = n;                    // all seats free at the start
        globalLock    = new ReentrantLock();
        seatAvailable = globalLock.newCondition();
    }

    // ── getSeats ─────────────────────────────────────────────────────────────

    /**
     * Takes a quick snapshot of every seat that is currently free.
     *
     * Think of this as glancing at the seating chart on the wall — it shows
     * you what was available at that exact moment, though by the time you
     * finish reading it someone else might have grabbed one.
     */
    public int[] getSeats() {
        // Hold the global lock while we read, so the list is consistent
        globalLock.lock();
        try {
            int[] free = new int[freeSeats];
            int k = 0;
            for (int j = 0; j < seats.length; j++) {
                if (seats[j]) free[k++] = j;  // collect each available seat number
            }
            return free;
        } finally {
            globalLock.unlock();
        }
    }

    // ── bookSeat ─────────────────────────────────────────────────────────────

    /**
     * Tries to book a specific seat number {@code k}.
     *
     * We lock just that one seat so nobody else can grab it at the same time,
     * then update the global counter if the booking succeeds.
     *
     * @return {@code true} if the seat was successfully booked,
     *         {@code false} if someone else got there first.
     */
    public boolean bookSeat(int k) {
        // Lock only seat k — all other seats remain accessible to other threads
        seatLocks[k].lock();
        try {
            globalLock.lock();
            try {
                if (seats[k]) {
                    // Great — the seat is free, mark it as taken
                    seats[k] = false;
                    freeSeats--;
                    return true;
                }
                // Somebody else just snagged it — better luck next time
                return false;
            } finally {
                globalLock.unlock();
            }
        } finally {
            seatLocks[k].unlock();
        }
    }

    // ── leaveSeat ────────────────────────────────────────────────────────────

    /**
     * The person in seat {@code k} is leaving — frees the seat back up and
     * lets anyone in the waiting room know that a spot has opened.
     *
     * This is the equivalent of someone standing up mid-show and the usher
     * quietly telling the queue "there's a seat free now!"
     */
    public void leaveSeat(int k) {
        // Lock seat k while we update it
        seatLocks[k].lock();
        try {
            globalLock.lock();
            try {
                seats[k] = true;    // seat is free again
                freeSeats++;

                // Wake up every thread that was patiently waiting for any seat
                seatAvailable.signalAll();
            } finally {
                globalLock.unlock();
            }
        } finally {
            seatLocks[k].unlock();
        }
    }

    // ── swapSeats ─────────────────────────────────────────────────────────────

    /**
     * Swaps the booking states of seats {@code a} and {@code b}.
     *
     * Maybe someone wants to move closer to the front, or swap with a friend.
     * Whatever the reason, we need to lock BOTH seats at once to make the
     * exchange safely.
     *
     * <p><b>Deadlock prevention:</b> we always lock the lower seat number
     * first, no matter what order the arguments arrive in. This way two threads
     * trying to swap the same pair of seats in opposite directions will never
     * end up in a standoff waiting for each other.
     */
    public void swapSeats(int a, int b) {
        // Consistent lock ordering — always grab the smaller index first
        int first  = Math.min(a, b);
        int second = Math.max(a, b);

        seatLocks[first].lock();
        seatLocks[second].lock();
        try {
            globalLock.lock();
            try {
                // Simple swap — like exchanging two name tags on the seats
                boolean temp   = seats[first];
                seats[first]   = seats[second];
                seats[second]  = temp;

                // A swap might have freed a seat, so nudge the waiting room
                seatAvailable.signalAll();
            } finally {
                globalLock.unlock();
            }
        } finally {
            // Release in reverse order — good housekeeping
            seatLocks[second].unlock();
            seatLocks[first].unlock();
        }
    }

    // ── waitAndBook ───────────────────────────────────────────────────────────

    /**
     * For the unlucky thread that found zero seats available.
     *
     * Instead of hammering the theatre with endless retries (busy waiting),
     * the thread quietly sits in the waiting room and goes to sleep. The moment
     * {@link #leaveSeat} or {@link #swapSeats} signals that something is free,
     * it wakes up, grabs the first available seat, and heads in.
     *
     * @param threadName used purely for the console message so we know who is waiting
     * @return the seat number that was booked, or {@code -1} if interrupted
     */
    public int waitAndBook(String threadName) {
        globalLock.lock();
        try {
            // Keep checking — a spurious wakeup doesn't mean a seat is actually free
            while (freeSeats == 0) {
                System.out.println(threadName + ": No seats available, waiting...");
                try {
                    // Go to sleep; the lock is released while we wait
                    seatAvailable.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return -1;  // someone cancelled us — exit gracefully
                }
            }

            // A seat opened up — find the first one and claim it immediately
            for (int j = 0; j < seats.length; j++) {
                if (seats[j]) {
                    seats[j] = false;
                    freeSeats--;
                    return j;   // here's your seat number, enjoy the show!
                }
            }
        } finally {
            globalLock.unlock();
        }
        return -1;  // should never reach here, but just in case
    }

    // ── main — Theatre Simulation ─────────────────────────────────────────────

    /**
     * Kicks off a chaotic but controlled simulation:
     * 100 eager theatre-goers (threads) compete for just 10 seats.
     * They book, swap, sit for a while, then leave — all concurrently.
     */
    public static void main(String[] args) throws InterruptedException {

        final int NUM_SEATS   = 10;
        final int NUM_THREADS = 100;

        Theatre theatre = new Theatre(NUM_SEATS);
        System.out.println("Theatre Simulation Started with " + NUM_SEATS
                + " seats and " + NUM_THREADS + " threads.");

        Thread[] threads = new Thread[NUM_THREADS];

        for (int i = 0; i < NUM_THREADS; i++) {
            final int threadId = i;

            threads[i] = new Thread(() -> {
                Random rand = new Random();
                String name = "Thread " + threadId;

                // Each person might try to book a seat more than once
                // (they leave and come back, or try a different seat)
                int attempts = rand.nextInt(3) + 1;

                for (int attempt = 0; attempt < attempts; attempt++) {

                    // ── Step 1: Check what's available right now ──────────
                    // Grab a snapshot of free seats and try to claim one
                    int[] available  = theatre.getSeats();
                    int   bookedSeat = -1;

                    if (available.length > 0) {
                        // Pick a random free seat from the snapshot
                        int pick = available[rand.nextInt(available.length)];
                        if (theatre.bookSeat(pick)) {
                            bookedSeat = pick;
                            System.out.println(name + ": Booked seat " + bookedSeat);
                        }
                        // If bookSeat returned false, another thread beat us to it —
                        // we'll fall through to the waiting-room path below
                    }

                    // ── Step 2: If we missed out, wait for a seat to open ─
                    // No more spinning — we sleep until someone leaves
                    if (bookedSeat == -1) {
                        bookedSeat = theatre.waitAndBook(name);
                        if (bookedSeat >= 0) {
                            System.out.println(name + ": Booked seat " + bookedSeat);
                        }
                    }

                    // If we still couldn't get a seat (e.g. interrupted), skip this round
                    if (bookedSeat < 0) continue;

                    // ── Step 3: Swap seats — now happens 50% of the time ──
                    // FIX 1: rand.nextInt(2) gives a 50% chance instead of 10%
                    // FIX 2: picks ANY random seat in the theatre (0 to NUM_SEATS-1)
                    //        instead of only free seats — so the swap always has
                    //        a valid target even when the theatre is full
                    if (rand.nextInt(2) == 0) {
                        // Pick any seat in the house, not just free ones
                        int otherSeat = rand.nextInt(NUM_SEATS);
                        if (otherSeat != bookedSeat) {
                            theatre.swapSeats(bookedSeat, otherSeat);
                            System.out.println(name + ": Swapped seats "
                                    + bookedSeat + " and " + otherSeat);
                            // Update our reference — we now physically sit in otherSeat
                            bookedSeat = otherSeat;
                        }
                    }

                    // ── Step 4: Enjoy the show for a bit ──────────────────
                    // Sit tight for a random duration between 50-200 ms
                    try { Thread.sleep(rand.nextInt(150) + 50); }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }

                    // ── Step 5: Time to leave ─────────────────────────────
                    // Free the seat and let the waiting room know
                    theatre.leaveSeat(bookedSeat);
                    System.out.println(name + ": Left seat " + bookedSeat);

                    // ── Step 6: Short breather before trying again ────────
                    // Simulates the person wandering off before deciding to
                    // come back for another attempt
                    try { Thread.sleep(rand.nextInt(50)); }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }

                } // end of attempts loop

            }); // end of thread lambda
        }

        // Start everyone rushing in at the same time
        for (Thread t : threads) t.start();

        // Wait for the last person to leave before printing the final message
        for (Thread t : threads) t.join();

        System.out.println("Theatre Simulation Ended.");
    }
}