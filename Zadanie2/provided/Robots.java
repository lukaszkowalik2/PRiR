import java.util.List;
public interface Robots {
	void boardSize( int rows, int cols );
	void setRobotControllers( List<RobotController> robotControllers );
	void initialPositions( List<Position> initialPositions );
	void moveRobotsToExit();
}
