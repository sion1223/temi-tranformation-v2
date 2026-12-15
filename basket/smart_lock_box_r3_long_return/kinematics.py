"""One pinned shutter: roof -> left wall -> separate under-floor return duct."""
import math
import numpy as np
PITCH=6.
TEETH=12
RADIUS=PITCH/(2*math.sin(math.pi/TEETH))
HEIGHT=112.
WIDTH=324.
DEPTH=255.
BASE=4.
DUCT_BOTTOM=-9.
BOTTOM_TRACK=-3.
TOTAL_HEIGHT=HEIGHT-DUCT_BOTTOM
TRAY_DOWN=62.
LIFT=HEIGHT-TRAY_DOWN
TOP=HEIGHT-7.
CENTRE_Z=TOP-RADIUS
LOWER_CENTRE_Z=BOTTOM_TRACK+RADIUS
LEAD_LEFT=308.
CORNER_LEFT=24.
CORNER_RIGHT=306.5
STRAIGHT=LEAD_LEFT-CORNER_LEFT
ARC=math.pi*RADIUS/2
VERTICAL=CENTRE_Z-LOWER_CENTRE_Z
LOWER_START=STRAIGHT+ARC+VERTICAL
BOTTOM_START=LOWER_START+ARC
SLATS=51
TRAVEL=291.
def guide(s,side='left'):
    if s<=STRAIGHT:return np.array([LEAD_LEFT-s,TOP])
    if s<STRAIGHT+ARC:
        a=(s-STRAIGHT)/RADIUS
        return np.array([CORNER_LEFT-RADIUS*math.sin(a),CENTRE_Z+RADIUS*math.cos(a)])
    if s<LOWER_START:return np.array([CORNER_LEFT-RADIUS,CENTRE_Z-(s-STRAIGHT-ARC)])
    if s<BOTTOM_START:
        a=(s-LOWER_START)/RADIUS
        return np.array([CORNER_LEFT-RADIUS*math.cos(a),LOWER_CENTRE_Z-RADIUS*math.sin(a)])
    return np.array([CORNER_LEFT+s-BOTTOM_START,BOTTOM_TRACK])
def hinges(progress,side='left',count=None):
    points,distances=[guide(progress)],[progress]
    for i in range(SLATS if count is None else count):
        lo,hi=distances[-1],distances[-1]+PITCH*1.2
        for _ in range(42):
            mid=(lo+hi)/2
            if np.linalg.norm(guide(mid)-points[-1])<PITCH:lo=mid
            else:hi=mid
        distances.append((lo+hi)/2);points.append(guide(distances[-1]))
    return np.array(points),distances
def slat_matrix(a,b,side='left'):
    dx=np.array([(b[0]-a[0])/PITCH,0,(b[1]-a[1])/PITCH])
    dy=np.array([0,-1,0]);m=np.eye(4)
    m[:3,0],m[:3,1],m[:3,2]=dx,dy,np.cross(dx,dy)
    m[:3,3]=[a[0],DEPTH+3,a[1]]
    return m
def phase(points,distances,side='upper'):
    lower=side=='lower'
    start=LOWER_START if lower else STRAIGHT
    cz=LOWER_CENTRE_Z if lower else CENTRE_Z
    # Empty lower wheel follows a virtual continuation so its tooth phase
    # matches the arriving tail. It transmits no force before engagement.
    if distances[-1]<=start+ARC:points,distances=hinges(distances[0],count=70)
    for p,s in zip(points,distances):
        if start+1e-6<s<start+ARC-1e-6:return -math.atan2(p[1]-cz,p[0]-CORNER_LEFT)
    raise ValueError('No hinge on wheel pitch circle')
def travel_at(f):
    if f<=16:return 0.
    if f<=72:return TRAVEL*(f-16)/56
    if f<=192:return TRAVEL
    return TRAVEL*(240-f)/48
def lift_at(f):
    if f<=72:return 0.
    if f<=108:return LIFT*(f-72)/36
    if f<=132:return LIFT
    if f<=168:return LIFT*(168-f)/36
    return 0.
