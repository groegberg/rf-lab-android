"""Measure how well rotation alone explains held-out image tracks in a capture."""
import argparse
from io import BytesIO
from pathlib import PurePosixPath
from zipfile import ZipFile

import cv2
import numpy as np
import yaml


def rotation(a, b):
    u, _, vt = np.linalg.svd(b.T @ a)
    return u @ np.diag([1, 1, np.linalg.det(u @ vt)]) @ vt


def rays(points, k, distortion):
    xy = cv2.undistortPoints(points.reshape(-1, 1, 2), k, distortion).reshape(-1, 2)
    rays = np.column_stack([xy, np.ones(len(xy))])
    return rays / np.linalg.norm(rays, axis=1, keepdims=True)


def check_pair(a, b, k, dist, rng):
    features = cv2.goodFeaturesToTrack(a, 360, .015, 10, blockSize=5)
    if features is None or len(features) < 40:
        return None
    opts = dict(winSize=(21, 21), maxLevel=3,
                criteria=(cv2.TERM_CRITERIA_EPS | cv2.TERM_CRITERIA_COUNT, 30, .01))
    forward, ok, _ = cv2.calcOpticalFlowPyrLK(a, b, features, None, **opts)
    back, ok_back, _ = cv2.calcOpticalFlowPyrLK(b, a, forward, None, **opts)
    start, end = features[:, 0], forward[:, 0]
    h, w = b.shape
    valid = (ok[:, 0] > 0) & (ok_back[:, 0] > 0) & (np.linalg.norm(back[:, 0]-start, axis=1)<.75)
    valid &= (end[:, 0]>8) & (end[:, 0]<w-8) & (end[:, 1]>8) & (end[:, 1]<h-8)
    start, end = start[valid], end[valid]
    if len(start) < 40:
        return None
    a_ray, b_ray = rays(start, k, dist), rays(end, k, dist)
    # Reserve alternating image cells for out-of-sample scoring.
    holdout = (np.floor(start[:, 0]/80) + np.floor(start[:, 1]/80)).astype(int) % 2 == 1
    train, test = np.flatnonzero(~holdout), np.flatnonzero(holdout)
    if min(len(train),len(test)) < 12:
        return None
    threshold = 1.5 / np.sqrt(k[0,0]*k[1,1])
    best = np.empty(0, dtype=int)
    for _ in range(120):
        sample = rng.choice(train, 3, replace=False)
        guess = rotation(a_ray[sample], b_ray[sample])
        inliers = train[np.linalg.norm(a_ray[train] @ guess.T - b_ray[train], axis=1) < threshold]
        if len(inliers) > len(best):
            best = inliers
    if len(best) < 8:
        return None
    R = rotation(a_ray[best], b_ray[best])
    projected, _ = cv2.projectPoints(a_ray[test] @ R.T, np.zeros(3), np.zeros(3), k, dist)
    flow = np.linalg.norm(end[test]-start[test], axis=1)
    residual = np.linalg.norm(projected[:,0]-end[test], axis=1)
    return len(test), np.median(flow), np.median(residual)


def replay(path, start, stop):
    rng = np.random.default_rng(42)
    with ZipFile(path) as z:
        prefix = next(n[:-len('imu0.csv')] for n in z.namelist() if n.endswith('/imu0.csv'))
        cam = yaml.safe_load(z.read(prefix+'config/kalibr_imucam_chain.yaml').decode().split('\n',1)[1])['cam0']
        fx, fy, cx, cy = cam['intrinsics']
        k = np.array([[fx,0,cx],[0,fy,cy],[0,0,1.]], dtype=float)
        dist = np.asarray(cam['distortion_coeffs'], dtype=float)
        trajectory = np.loadtxt(BytesIO(z.read(prefix+'vio_camera_trajectory.csv')), delimiter=',', skiprows=1, usecols=0, ndmin=1)
        timestamped = sorted((int(PurePosixPath(n).stem), n) for n in z.namelist() if n.startswith(prefix+'cam0/') and n.endswith('.png'))
        names = [name for ns, name in timestamped if start <= (ns-trajectory[0])*1e-9 <= stop]
        print('frames',len(names),'adjacent pairs', max(0,len(names)-1))
        previous = None
        rows = []
        for name in names:
            image=cv2.imdecode(np.frombuffer(z.read(name),dtype=np.uint8),cv2.IMREAD_GRAYSCALE)
            if previous is not None:
                result=check_pair(previous,image,k,dist,rng)
                if result is not None:
                    rows.append(result)
            previous=image
        if not rows:
            print('Insufficient feature support')
            return
        print('scored pairs',len(rows),'median held-out tracks, raw flow px, rotation residual px',
              np.round(np.median(rows,axis=0),3))
        print('per-pair residuals px', np.round(np.array(rows)[:,2],2))


if __name__ == '__main__':
    args=argparse.ArgumentParser(description=__doc__)
    args.add_argument('archive')
    args.add_argument('start',type=float,help='seconds after first recorded pose')
    args.add_argument('stop',type=float)
    options=args.parse_args()
    cv2.setNumThreads(1)
    replay(options.archive,options.start,options.stop)
