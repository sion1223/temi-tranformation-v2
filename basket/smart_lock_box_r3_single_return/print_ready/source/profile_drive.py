"""Generate the roller-sprocket tooth clearance envelope at path transitions."""
import math
import numpy as np
import manifold3d as md
import kinematics as K

def profile():
    # A pin-jointed chain follows chords, not an arc-length belt. Include the
    # entry/exit transition in the tooth pockets instead of relying solely on
    # circular holes centred on the pitch circle.
    centres = set()
    for p in np.linspace(0, 12.2, 245):
        points, distances = K.hinges(float(p), 'left')
        points,distances=K.hinges(float(p),count=70)
        for drive,cz in [('upper',K.CENTRE_Z),('lower',K.LOWER_CENTRE_Z)]:
            angle=K.phase(points,distances,drive)
            c,s=math.cos(angle),math.sin(angle)
            for point in points:
                x,z=point-np.array([K.CORNER_LEFT,cz])
                if math.hypot(x,z)>K.RADIUS+3.2:continue
                x,z=c*x-s*z,s*x+c*z
                a=math.atan2(z,x)
                sector=round(a/(2*math.pi/K.TEETH))
                a-=sector*2*math.pi/K.TEETH
                radius=math.hypot(x,z)
                centres.add((round(radius*math.cos(a),2),round(radius*math.sin(a),2)))
    cutters = []
    for x, z in sorted(centres):
        cutters.append(md.CrossSection.circle(1.95, 48).translate((x, z)))
    tooth = md.CrossSection.batch_boolean(cutters, md.OpType.Add)
    all_teeth = [tooth.rotate(i*360/K.TEETH) for i in range(K.TEETH)]
    cuts = md.CrossSection.batch_boolean(all_teeth, md.OpType.Add)
    section = md.CrossSection.circle(K.RADIUS+1, 192) - cuts
    # CrossSection XY -> assembled XZ. Symmetric teeth allow this reflection.
    return section.extrude(3.5).rotate((90, 0, 0)).translate((0, 5.75, 0))

if __name__ == '__main__':
    solid = profile()
    print(solid.status(), solid.volume(), solid.num_tri())
