import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

public class RobotEscapeCoordinator implements Robots {
	private enum Cell { UNKNOWN, FREE, WALL }

	private final ReentrantLock lock = new ReentrantLock();
	private final Condition stateChanged = lock.newCondition();
	private final List<Bot> bots = new ArrayList<>();

	private List<RobotController> controllers = List.of();
	private int rows;
	private int cols;
	private Cell[][] board;
	private Bot[][] occupant;
	private int[][] distance;
	private int boardVersion;
	private int distanceVersion = -1;
	private Position exit;

	public RobotEscapeCoordinator() {
	}

	@Override
	public void boardSize(int rows, int cols) {
		this.rows = rows;
		this.cols = cols;
		board = new Cell[rows][cols];
		occupant = new Bot[rows][cols];
		distance = new int[rows][cols];
		for (int r = 0; r < rows; r++) {
			for (int c = 0; c < cols; c++) {
				boolean edge = r == 0 || c == 0 || r == rows - 1 || c == cols - 1;
				board[r][c] = edge ? Cell.WALL : Cell.UNKNOWN;
			}
		}
	}

	@Override
	public void setRobotControllers(List<RobotController> robotControllers) {
		controllers = new ArrayList<>(robotControllers);
	}

	@Override
	public void initialPositions(List<Position> initialPositions) {
		lock.lock();
		try {
			for (int i = 0; i < controllers.size(); i++) {
				Bot bot = new Bot(controllers.get(i), initialPositions.get(i));
				bots.add(bot);
				setCell(bot.position, Cell.FREE);
				setOccupant(bot.position, bot);
				bot.controller.setListener(bot);
			}
		} finally {
			lock.unlock();
		}
	}

	@Override
	public void moveRobotsToExit() {
		List<Thread> threads = new ArrayList<>();
		for (Bot bot : bots) {
			Thread thread = new Thread(bot::drive, "robot-" + bot.controller.getRobotID());
			threads.add(thread);
			thread.start();
		}
		for (Thread thread : threads) {
			joinUninterruptibly(thread);
		}
	}

	private void joinUninterruptibly(Thread thread) {
		boolean interrupted = false;
		while (true) {
			try {
				thread.join();
				break;
			} catch (InterruptedException e) {
				interrupted = true;
			}
		}
		if (interrupted) {
			Thread.currentThread().interrupt();
		}
	}

	private final class Bot implements RobotControllerListener {
		private final RobotController controller;
		private Position position;
		private Position target;
		private boolean moveFinished;
		private boolean exited;
		private Thread callbackThread;

		private Bot(RobotController controller, Position position) {
			this.controller = controller;
			this.position = position;
		}

		private void drive() {
			lock.lock();
			try {
				while (!exited) {
					Direction step = reserveStep();
					if (step == null) {
						stateChanged.await();
					} else {
						move(step);
					}
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} finally {
				lock.unlock();
			}
		}

		private void move(Direction step) throws InterruptedException {
			moveFinished = false;
			lock.unlock();
			try {
				controller.moveRobot(step);
			} finally {
				lock.lock();
			}
			while (!moveFinished) {
				stateChanged.await();
			}
			awaitCallbackThread();
		}

		private void awaitCallbackThread() {
			Thread thread = callbackThread;
			callbackThread = null;
			if (thread == null || thread == Thread.currentThread()) {
				return;
			}
			lock.unlock();
			try {
				joinUninterruptibly(thread);
			} finally {
				lock.lock();
			}
		}

		@Override
		public void moveDone(Position newPosition, MoveResult moveResult) {
			lock.lock();
			try {
				applyResult(moveResult);
				callbackThread = Thread.currentThread();
				moveFinished = true;
				stateChanged.signalAll();
			} finally {
				lock.unlock();
			}
		}

		private Direction reserveStep() {
			updateDistances();
			Direction best = null;
			int bestDistance = distanceAt(position);
			for (Direction direction : Direction.values()) {
				Position next = neighbour(position, direction);
				if (isInside(next) && distanceAt(next) < bestDistance && occupantAt(next) == null) {
					best = direction;
					bestDistance = distanceAt(next);
					target = next;
				}
			}
			if (best != null) {
				setOccupant(target, this);
			}
			return best;
		}

		private void applyResult(MoveResult result) {
			if (target == null) {
				return;
			}
			switch (result) {
				case SUCCESS -> {
					setOccupant(position, null);
					setCell(target, Cell.FREE);
					position = target;
				}
				case FAILURE -> {
					setCell(target, Cell.WALL);
					setOccupant(target, null);
				}
				case EXIT_FOUND -> {
					if (exit == null) {
						exit = target;
						setCell(target, Cell.FREE);
						boardVersion++;
					}
					setOccupant(position, null);
					setOccupant(target, null);
					position = null;
					exited = true;
				}
			}
			target = null;
		}
	}

	private void updateDistances() {
		if (distanceVersion == boardVersion) {
			return;
		}
		Queue<Position> queue = new ArrayDeque<>();
		for (int r = 0; r < rows; r++) {
			for (int c = 0; c < cols; c++) {
				distance[r][c] = Integer.MAX_VALUE;
				if (exit == null && board[r][c] == Cell.UNKNOWN) {
					distance[r][c] = 0;
					queue.add(new Position(r, c));
				}
			}
		}
		if (exit != null) {
			distance[exit.row()][exit.col()] = 0;
			queue.add(exit);
		}
		while (!queue.isEmpty()) {
			Position current = queue.remove();
			for (Direction direction : Direction.values()) {
				Position next = neighbour(current, direction);
				if (isInside(next) && distanceAt(next) == Integer.MAX_VALUE && isPassable(next)) {
					distance[next.row()][next.col()] = distanceAt(current) + 1;
					queue.add(next);
				}
			}
		}
		distanceVersion = boardVersion;
	}

	private boolean isPassable(Position p) {
		Cell cell = board[p.row()][p.col()];
		return exit == null ? cell == Cell.FREE : cell != Cell.WALL;
	}

	private void setCell(Position p, Cell cell) {
		if (board[p.row()][p.col()] != cell) {
			board[p.row()][p.col()] = cell;
			boardVersion++;
		}
	}

	private void setOccupant(Position p, Bot bot) {
		occupant[p.row()][p.col()] = bot;
	}

	private Bot occupantAt(Position p) {
		return occupant[p.row()][p.col()];
	}

	private int distanceAt(Position p) {
		return distance[p.row()][p.col()];
	}

	private boolean isInside(Position p) {
		return p.row() >= 0 && p.col() >= 0 && p.row() < rows && p.col() < cols;
	}

	private Position neighbour(Position p, Direction direction) {
		return switch (direction) {
			case UP -> new Position(p.row() - 1, p.col());
			case DOWN -> new Position(p.row() + 1, p.col());
			case LEFT -> new Position(p.row(), p.col() - 1);
			case RIGHT -> new Position(p.row(), p.col() + 1);
		};
	}
}
