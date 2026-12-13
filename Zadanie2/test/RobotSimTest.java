import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Local simulator for RobotEscapeCoordinator. Not part of the submission. */
public class RobotSimTest {

	static final class Sim {
		final char[][] g;            // '#' wall, '.' free, 'E' exit
		final int rows, cols;
		final int[][] occ;           // robot index + 1, 0 = empty
		final int[][] wallHits;
		final int[][] targeted;      // moves currently aimed at the cell
		final Random rnd;
		final List<String> errors = Collections.synchronizedList(new ArrayList<>());
		final AtomicInteger inFlight = new AtomicInteger(), maxInFlight = new AtomicInteger();
		final AtomicInteger moves = new AtomicInteger(), exited = new AtomicInteger();
		final int maxDelayMs;

		Sim(char[][] g, long seed, int maxDelayMs) {
			this.g = g; rows = g.length; cols = g[0].length;
			occ = new int[rows][cols]; wallHits = new int[rows][cols]; targeted = new int[rows][cols];
			rnd = new Random(seed); this.maxDelayMs = maxDelayMs;
		}
		void err(String s) { if (errors.size() < 20) errors.add(s); }
	}

	static final class Ctrl implements RobotController {
		final Sim sim; final int idx; final int id;
		Position pos; RobotControllerListener listener; Thread driver;
		final AtomicBoolean busy = new AtomicBoolean();   // from moveRobot until moveDone has RETURNED
		boolean gone;

		Ctrl(Sim sim, int idx, Position p) { this.sim = sim; this.idx = idx; this.id = 100 + idx; this.pos = p; }
		public int getRobotID() { return id; }
		public void setListener(RobotControllerListener l) { listener = l; }

		public void moveRobot(Direction d) {
			if (driver == null) driver = Thread.currentThread();
			else if (driver != Thread.currentThread()) sim.err("robot " + idx + " driven by two threads");
			if (!busy.compareAndSet(false, true)) sim.err("robot " + idx + ": moveRobot before previous moveDone returned");
			Position t;
			synchronized (sim) {
				if (gone) { sim.err("robot " + idx + " moved after exit"); return; }
				t = new Position(pos.row() + (d == Direction.DOWN ? 1 : d == Direction.UP ? -1 : 0),
						pos.col() + (d == Direction.RIGHT ? 1 : d == Direction.LEFT ? -1 : 0));
				if (sim.targeted[t.row()][t.col()]++ > 0) sim.err("two robots aim at " + t);
				int o = sim.occ[t.row()][t.col()];
				if (o != 0) sim.err("robot " + idx + " moves onto robot " + (o - 1) + " at " + t);
			}
			int now = sim.inFlight.incrementAndGet();
			sim.maxInFlight.accumulateAndGet(now, Math::max);
			int delay = sim.rnd.nextInt(sim.maxDelayMs + 1);
			final Position target = t;
			new Thread(() -> {
				try { Thread.sleep(delay); } catch (InterruptedException e) { }
				Position np; MoveResult res;
				synchronized (sim) {
					sim.targeted[target.row()][target.col()]--;
					char c = sim.g[target.row()][target.col()];
					if (c == '#') {
						if (++sim.wallHits[target.row()][target.col()] > 1) sim.err("second hit on wall " + target);
						np = pos; res = MoveResult.FAILURE;
					} else if (c == 'E') {
						sim.occ[pos.row()][pos.col()] = 0; pos = null; gone = true;
						np = null; res = MoveResult.EXIT_FOUND; sim.exited.incrementAndGet();
					} else {
						if (sim.occ[target.row()][target.col()] != 0) sim.err("collision at " + target);
						sim.occ[pos.row()][pos.col()] = 0; sim.occ[target.row()][target.col()] = idx + 1;
						pos = target; np = pos; res = MoveResult.SUCCESS;
					}
				}
				sim.moves.incrementAndGet();
				sim.inFlight.decrementAndGet();
				long t0 = System.nanoTime();
				listener.moveDone(np, res);
				if (System.nanoTime() - t0 > 100_000_000L) sim.err("moveDone took > 0.1s");
				busy.set(false);
			}).start();
		}
	}

	// ---------- boards ----------

	static char[][] maze(int h, int w, double loops, Random rnd) {
		char[][] g = new char[h][w];
		for (char[] row : g) Arrays.fill(row, '#');
		Deque<int[]> st = new ArrayDeque<>();
		g[1][1] = '.'; st.push(new int[] { 1, 1 });
		int[][] dirs = { { 2, 0 }, { -2, 0 }, { 0, 2 }, { 0, -2 } };
		while (!st.isEmpty()) {
			int[] cur = st.peek();
			List<int[]> opts = new ArrayList<>();
			for (int[] d : dirs) {
				int r = cur[0] + d[0], c = cur[1] + d[1];
				if (r > 0 && c > 0 && r < h - 1 && c < w - 1 && g[r][c] == '#') opts.add(new int[] { r, c, d[0] / 2, d[1] / 2 });
			}
			if (opts.isEmpty()) { st.pop(); continue; }
			int[] o = opts.get(rnd.nextInt(opts.size()));
			g[cur[0] + o[2]][cur[1] + o[3]] = '.'; g[o[0]][o[1]] = '.';
			st.push(new int[] { o[0], o[1] });
		}
		for (int r = 1; r < h - 1; r++)
			for (int c = 1; c < w - 1; c++)
				if (g[r][c] == '#' && rnd.nextDouble() < loops) g[r][c] = '.';
		return g;
	}

	static char[][] parse(String... lines) {
		char[][] g = new char[lines.length][];
		for (int i = 0; i < lines.length; i++) g[i] = lines[i].toCharArray();
		return g;
	}

	// ---------- run ----------

	static String run(char[][] g, List<Position> starts, long seed, int maxDelayMs, long timeoutMs) throws Exception {
		Sim sim = new Sim(g, seed, maxDelayMs);
		List<RobotController> ctrls = new ArrayList<>();
		for (int i = 0; i < starts.size(); i++) {
			Position p = starts.get(i);
			ctrls.add(new Ctrl(sim, i, p));
			sim.occ[p.row()][p.col()] = i + 1;
		}
		RobotEscapeCoordinator rc = new RobotEscapeCoordinator();
		long t0 = System.nanoTime();
		rc.boardSize(sim.rows, sim.cols);
		rc.setRobotControllers(ctrls);
		rc.initialPositions(starts);
		if (System.nanoTime() - t0 > 100_000_000L) sim.err("setup took > 0.1s");
		Thread runner = new Thread(rc::moveRobotsToExit);
		runner.start();
		runner.join(timeoutMs);
		if (runner.isAlive()) {
			sim.err("TIMEOUT: moveRobotsToExit did not return, exited " + sim.exited + "/" + starts.size());
			if (System.getenv("DUMP") != null) {
				for (RobotController c : ctrls) { Ctrl k = (Ctrl) c; if (!k.gone) System.out.println("left: robot " + k.idx + " at " + k.pos + " busy=" + k.busy); }
				for (char[] row : g) System.out.println(new String(row));
				Thread.getAllStackTraces().forEach((t, st) -> {
					if (t.getName().startsWith("robot-") || t.getName().startsWith("Thread-")) {
						System.out.println(t.getName() + " " + t.getState());
						for (StackTraceElement e : st) System.out.println("    " + e);
					}
				});
			}
		}
		else {
			if (sim.exited.get() != starts.size()) sim.err("returned with only " + sim.exited + "/" + starts.size() + " exited");
			for (RobotController c : ctrls) {
				Thread d = ((Ctrl) c).driver;
				if (d != null && d.isAlive()) sim.err("driver thread still alive after return");
			}
			Set<Thread> drivers = new HashSet<>();
			for (RobotController c : ctrls) if (((Ctrl) c).driver != null) drivers.add(((Ctrl) c).driver);
			if (drivers.size() != (int) ctrls.stream().filter(c -> ((Ctrl) c).driver != null).count())
				sim.err("one thread drove several robots");
		}
		if (starts.size() > 1 && sim.maxInFlight.get() < 2) sim.err("no concurrent moves observed");
		return sim.errors.isEmpty() ? null : String.join("; ", sim.errors)
				+ " [moves=" + sim.moves + " maxInFlight=" + sim.maxInFlight + "]";
	}

	static List<Position> randomStarts(char[][] g, int n, Random rnd) {
		List<Position> free = new ArrayList<>();
		for (int r = 0; r < g.length; r++) for (int c = 0; c < g[0].length; c++) if (g[r][c] == '.') free.add(new Position(r, c));
		Collections.shuffle(free, rnd);
		return new ArrayList<>(free.subList(0, Math.min(n, free.size())));
	}

	public static void main(String[] args) throws Exception {
		int iterations = args.length > 0 ? Integer.parseInt(args[0]) : 200;
		int from = args.length > 1 ? Integer.parseInt(args[1]) : 0;
		boolean fixed = from == 0;
		AtomicInteger failures = new AtomicInteger();

		// Hand-made: 3 robots stacked in a dead-end column + one more, exit far away (like the assignment picture).
		char[][] pic = parse(
				"################",
				"#.###...#.#...##",
				"#.###.#.#.#.#.E#",
				"#.....#...#.#..#",
				"#.###.#.#...#.##",
				"#.#.#.#.#####..#",
				"#.#.#.#.....#..#",
				"#.#...#.###....#",
				"################");
		List<Position> picStarts = List.of(new Position(5, 1), new Position(6, 1), new Position(7, 1), new Position(7, 3), new Position(4, 11));
		for (int i = 0; fixed && i < 20; i++) {
			String e = run(pic, picStarts, i, 3, 20000);
			if (e != null) { failures.incrementAndGet(); System.out.println("picture seed " + i + ": " + e); }
		}

		// Head-on in a 1-wide corridor, exit at one end.
		char[][] corridor = parse("###########", "#E........#", "###########");
		String e0 = fixed ? run(corridor, List.of(new Position(1, 9), new Position(1, 5), new Position(1, 2)), 1, 3, 20000) : null;
		if (e0 != null) { failures.incrementAndGet(); System.out.println("corridor: " + e0); }

		// Random mazes, several coordinators running at once.
		ExecutorService pool = Executors.newFixedThreadPool(4);
		List<Future<?>> fs = new ArrayList<>();
		for (int it = from; it < from + iterations; it++) {
			final int seed = it;
			fs.add(pool.submit(() -> {
				Random rnd = new Random(seed);
				int h = 2 * (3 + rnd.nextInt(10)) + 1, w = 2 * (3 + rnd.nextInt(15)) + 1;
				char[][] g = maze(h, w, rnd.nextDouble() * 0.3, rnd);
				List<Position> free = randomStarts(g, Integer.MAX_VALUE, rnd);
				Position ex = free.get(0);
				g[ex.row()][ex.col()] = 'E';
				// The spec guarantees every robot can reach the exit: drop sealed pockets made by the loop step.
				boolean[][] seen = new boolean[h][w];
				Deque<Position> q = new ArrayDeque<>(List.of(ex));
				seen[ex.row()][ex.col()] = true;
				while (!q.isEmpty()) {
					Position p = q.poll();
					for (int[] d : new int[][] { { 1, 0 }, { -1, 0 }, { 0, 1 }, { 0, -1 } }) {
						int r = p.row() + d[0], c = p.col() + d[1];
						if (g[r][c] != '#' && !seen[r][c]) { seen[r][c] = true; q.add(new Position(r, c)); }
					}
				}
				free.removeIf(p -> !seen[p.row()][p.col()]);
				int n = 1 + rnd.nextInt(Math.max(1, Math.min(free.size() - 1, seed % 3 == 0 ? free.size() / 2 : 12)));
				List<Position> starts = new ArrayList<>(free.subList(1, 1 + n));
				try {
					String e = run(g, starts, seed, 1 + seed % 5, 30000);
					if (e != null) {
						failures.incrementAndGet();
						System.out.println("seed " + seed + " (" + h + "x" + w + ", " + n + " robots): " + e);
					}
				} catch (Exception ex2) {
					failures.incrementAndGet();
					ex2.printStackTrace();
				}
				return null;
			}));
		}
		for (Future<?> f : fs) f.get();
		pool.shutdown();
		System.out.println(failures.get() == 0 ? "ALL OK (" + (iterations + 21) + " runs)" : "FAILURES: " + failures.get());
		System.exit(failures.get() == 0 ? 0 : 1);
	}
}
