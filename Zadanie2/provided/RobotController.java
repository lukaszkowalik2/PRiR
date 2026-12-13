public interface RobotController {
	int getRobotID();
	void setListener( RobotControllerListener listener );
	void moveRobot( Direction direction );
}
