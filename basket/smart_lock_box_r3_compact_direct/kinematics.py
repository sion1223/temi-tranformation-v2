"""Two opposed pin-jointed shutters that retract into the existing side pockets.

Coordinates in millimetres. Each pair of consecutive hinge centres stays
exactly PITCH apart, including the straight-to-arc transitions.
"""
import math
import numpy as np

PITCH = 6.0
TEETH = 12
RADIUS = PITCH / (2 * math.sin(math.pi / TEETH))
HEIGHT = 128.0
BASE = 4.0
TRAY_DOWN = 66.0
LIFT = HEIGHT - TRAY_DOWN
TOP = HEIGHT - 7.0
CENTRE_Z = TOP - RADIUS
LEAD_LEFT = 128.35
LEAD_RIGHT = 133.15
CORNER_LEFT = 24.0
CORNER_RIGHT = 237.5
STRAIGHT = LEAD_LEFT - CORNER_LEFT
ARC = math.pi * RADIUS / 2
SLATS = 19
# Keep three pin centres on the drive bend at full opening. The leading lip
# is already outside the clear aperture here; feeding the whole leading edge
# down the vertical channel would disengage the motor from the shutter.
TRAVEL = 110.0


def guide(s, side):
    direction = -1 if side == 'left' else 1
    leading = LEAD_LEFT if side == 'left' else LEAD_RIGHT
    corner = CORNER_LEFT if side == 'left' else CORNER_RIGHT
    if s <= STRAIGHT:
        return np.array([leading + direction*s, TOP])
    if s < STRAIGHT + ARC:
        angle = (s-STRAIGHT) / RADIUS
        return np.array([corner + direction*RADIUS*math.sin(angle),
                         CENTRE_Z + RADIUS*math.cos(angle)])
    return np.array([corner + direction*RADIUS, CENTRE_Z-(s-STRAIGHT-ARC)])


def hinges(progress, side):
    points, distances = [guide(progress, side)], [progress]
    for index in range(SLATS):
        low, high = distances[-1], distances[-1] + PITCH*1.2
        for iteration in range(45):
            middle = (low+high)/2
            if np.linalg.norm(guide(middle, side)-points[-1]) < PITCH:
                low = middle
            else:
                high = middle
        distances.append((low+high)/2)
        points.append(guide(distances[-1], side))
    return np.array(points), distances


def slat_matrix(a, b, side):
    direction = np.array([(b[0]-a[0])/PITCH, 0., (b[1]-a[1])/PITCH])
    along_y = np.array([0., -1. if side == 'left' else 1., 0.])
    normal = np.cross(direction, along_y)
    matrix = np.eye(4)
    matrix[:3, 0], matrix[:3, 1], matrix[:3, 2] = direction, along_y, normal
    matrix[:3, 3] = [a[0], 327. if side == 'left' else 0., a[1]]
    return matrix


def travel_at(frame):
    if frame <= 16:
        return 0.
    if frame <= 72:
        return TRAVEL*(frame-16)/56
    if frame <= 192:
        return TRAVEL
    return TRAVEL*(240-frame)/48


def lift_at(frame):
    if frame <= 72:
        return 0.
    if frame <= 108:
        return LIFT*(frame-72)/36
    if frame <= 132:
        return LIFT
    if frame <= 168:
        return LIFT*(168-frame)/36
    return 0.


def phase(points, distances, side):
    corner = CORNER_LEFT if side == 'left' else CORNER_RIGHT
    for point, distance in zip(points, distances):
        if STRAIGHT+1e-6 < distance < STRAIGHT+ARC-1e-6:
            return -math.atan2(point[1]-CENTRE_Z, point[0]-corner)
    raise ValueError('No hinge engaged on the drive sprocket')
