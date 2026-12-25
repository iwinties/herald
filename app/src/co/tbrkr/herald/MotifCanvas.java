package co.tbrkr.herald;

import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;

/**
 * Android Canvas renderer for portable LookMotif.DrawList primitives.
 * Pure vector drawing (zero offscreen bitmaps) plus crisp integer-grid pixel rendering.
 */
final class MotifCanvas {
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pixelPaint = new Paint();
    private final Path path = new Path();
    private final RectF rect = new RectF();

    MotifCanvas() {
        fillPaint.setStyle(Paint.Style.FILL);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        strokePaint.setStrokeJoin(Paint.Join.ROUND);
        pixelPaint.setStyle(Paint.Style.FILL);
        pixelPaint.setAntiAlias(false);
    }

    void draw(Canvas canvas, LookMotif.DrawList list, float left, float top, float width, float height, int alpha255) {
        draw(canvas, list, left, top, width, height, alpha255, null);
    }

    void draw(Canvas canvas, LookMotif.DrawList list, float left, float top, float width, float height,
              int alpha255, LookMotif.MotionPose partPose) {
        if (list == null || list.ops.isEmpty() || width <= 0f || height <= 0f || alpha255 <= 0) return;
        float sx = list.width > 0f ? width / list.width : 1f;
        float sy = list.height > 0f ? height / list.height : 1f;
        int save = canvas.save();
        canvas.translate(left, top);
        canvas.scale(sx, sy);
        for (int i = 0; i < list.ops.size(); i++) {
            LookMotif.Op op = list.ops.get(i);
            boolean transformOp = partPose != null && partPose.part != null
                    && partPose.part.equals(op.part) && !partPose.isIdentity();
            int effAlpha = transformOp ? Math.round(alpha255 * partPose.alpha) : alpha255;
            if (effAlpha <= 0) continue;
            int opSave = -1;
            if (transformOp) {
                opSave = canvas.save();
                if (partPose.tx != 0f || partPose.ty != 0f) canvas.translate(partPose.tx, partPose.ty);
                if (partPose.rotationDeg != 0f) canvas.rotate(partPose.rotationDeg, op.pivotX, op.pivotY);
                if (partPose.scaleX != 1f || partPose.scaleY != 1f) {
                    canvas.scale(partPose.scaleX, partPose.scaleY, op.pivotX, op.pivotY);
                }
            }
            int c1 = Style.scaleAlpha(op.color, effAlpha);
            switch (op.kind) {
                case FILL_RECT:
                    fillPaint.setShader(null);
                    fillPaint.setColor(c1);
                    canvas.drawRect(op.x, op.y, op.x + op.w, op.y + op.h, fillPaint);
                    break;
                case FILL_ROUND_RECT:
                    fillPaint.setShader(null);
                    fillPaint.setColor(c1);
                    rect.set(op.x, op.y, op.x + op.w, op.y + op.h);
                    canvas.drawRoundRect(rect, op.rx, op.ry, fillPaint);
                    break;
                case STROKE_ROUND_RECT:
                    strokePaint.setPathEffect(null);
                    strokePaint.setColor(c1);
                    strokePaint.setStrokeWidth(op.strokeWidth);
                    rect.set(op.x, op.y, op.x + op.w, op.y + op.h);
                    canvas.drawRoundRect(rect, op.rx, op.ry, strokePaint);
                    break;
                case STROKE_DASH_ROUND_RECT:
                    strokePaint.setColor(c1);
                    strokePaint.setStrokeWidth(op.strokeWidth);
                    strokePaint.setPathEffect(op.dashes != null && op.dashes.length >= 2
                            ? new DashPathEffect(op.dashes, 0f) : null);
                    rect.set(op.x, op.y, op.x + op.w, op.y + op.h);
                    canvas.drawRoundRect(rect, op.rx, op.ry, strokePaint);
                    strokePaint.setPathEffect(null);
                    break;
                case FILL_CIRCLE:
                    fillPaint.setShader(null);
                    fillPaint.setColor(c1);
                    canvas.drawCircle(op.x, op.y, op.rx, fillPaint);
                    break;
                case STROKE_CIRCLE:
                    strokePaint.setPathEffect(null);
                    strokePaint.setColor(c1);
                    strokePaint.setStrokeWidth(op.strokeWidth);
                    canvas.drawCircle(op.x, op.y, op.rx, strokePaint);
                    break;
                case FILL_ELLIPSE:
                    fillPaint.setShader(null);
                    fillPaint.setColor(c1);
                    rect.set(op.x - op.rx, op.y - op.ry, op.x + op.rx, op.y + op.ry);
                    canvas.drawOval(rect, fillPaint);
                    break;
                case STROKE_ELLIPSE:
                    strokePaint.setPathEffect(null);
                    strokePaint.setColor(c1);
                    strokePaint.setStrokeWidth(op.strokeWidth);
                    rect.set(op.x - op.rx, op.y - op.ry, op.x + op.rx, op.y + op.ry);
                    canvas.drawOval(rect, strokePaint);
                    break;
                case STROKE_ARC:
                    strokePaint.setPathEffect(null);
                    strokePaint.setColor(c1);
                    strokePaint.setStrokeWidth(op.strokeWidth);
                    rect.set(op.x - op.rx, op.y - op.ry, op.x + op.rx, op.y + op.ry);
                    canvas.drawArc(rect, op.startAngle, op.sweepAngle, false, strokePaint);
                    break;
                case FILL_PATH:
                    if (op.points != null && op.points.length >= 6) {
                        if (op.gradColors != null && op.gradColors.length >= 2) {
                            int[] scaled = new int[op.gradColors.length];
                            for (int ci = 0; ci < scaled.length; ci++) {
                                scaled[ci] = Style.scaleAlpha(op.gradColors[ci], effAlpha);
                            }
                            float gx0 = op.x, gy0 = op.y, gx1 = op.w, gy1 = op.h;
                            if (Math.abs(gx1 - gx0) < 1e-3f && Math.abs(gy1 - gy0) < 1e-3f) gy1 = gy0 + 1f;
                            float[] stops = (op.gradStops != null && op.gradStops.length == scaled.length) ? op.gradStops : null;
                            // A shader is drawn with the paint's own alpha, which the shape before may have lowered.
                            fillPaint.setColor(0xFF000000);
                            fillPaint.setShader(new LinearGradient(gx0, gy0, gx1, gy1, scaled, stops, Shader.TileMode.CLAMP));
                        } else {
                            fillPaint.setShader(null);
                            fillPaint.setColor(c1);
                        }
                        path.rewind();
                        path.moveTo(op.points[0], op.points[1]);
                        for (int p = 2; p + 1 < op.points.length; p += 2) {
                            path.lineTo(op.points[p], op.points[p + 1]);
                        }
                        path.close();
                        canvas.drawPath(path, fillPaint);
                        fillPaint.setShader(null);
                    }
                    break;
                case STROKE_PATH:
                    if (op.points != null && op.points.length >= 4) {
                        strokePaint.setPathEffect(null);
                        strokePaint.setColor(c1);
                        strokePaint.setStrokeWidth(op.strokeWidth);
                        path.rewind();
                        path.moveTo(op.points[0], op.points[1]);
                        for (int p = 2; p + 1 < op.points.length; p += 2) {
                            path.lineTo(op.points[p], op.points[p + 1]);
                        }
                        canvas.drawPath(path, strokePaint);
                    }
                    break;
                case LINE:
                    strokePaint.setPathEffect(null);
                    strokePaint.setColor(c1);
                    strokePaint.setStrokeWidth(op.strokeWidth);
                    canvas.drawLine(op.x, op.y, op.w, op.h, strokePaint);
                    break;
                case LINEAR_GRAD: {
                    fillPaint.setColor(0xFF000000);
                    float x0 = op.points != null && op.points.length >= 4 ? op.points[0] : op.x;
                    float y0 = op.points != null && op.points.length >= 4 ? op.points[1] : op.y;
                    float x1 = op.points != null && op.points.length >= 4 ? op.points[2] : op.x;
                    float y1 = op.points != null && op.points.length >= 4 ? op.points[3] : op.y + op.h;
                    if (Math.abs(x1 - x0) < 1e-3f && Math.abs(y1 - y0) < 1e-3f) y1 = y0 + 1f;
                    if (op.gradColors != null && op.gradColors.length >= 2) {
                        int[] scaled = new int[op.gradColors.length];
                        for (int ci = 0; ci < scaled.length; ci++) {
                            scaled[ci] = Style.scaleAlpha(op.gradColors[ci], effAlpha);
                        }
                        float[] stops = (op.gradStops != null && op.gradStops.length == scaled.length) ? op.gradStops : null;
                        fillPaint.setShader(new LinearGradient(x0, y0, x1, y1, scaled, stops, Shader.TileMode.CLAMP));
                    } else {
                        int c2 = Style.scaleAlpha(op.color2, effAlpha);
                        fillPaint.setShader(new LinearGradient(x0, y0, x1, y1, c1, c2, Shader.TileMode.CLAMP));
                    }
                    rect.set(op.x, op.y, op.x + op.w, op.y + op.h);
                    if (op.rx > 0f) canvas.drawRoundRect(rect, op.rx, op.ry, fillPaint);
                    else canvas.drawRect(rect, fillPaint);
                    fillPaint.setShader(null);
                    break;
                }
                case PIXEL_GRID:
                    if (op.pixels != null && op.pixelColors != null) {
                        float cell = op.w;
                        for (int r = 0; r < op.pixels.length; r++) {
                            String row = op.pixels[r];
                            for (int c = 0; c < row.length(); c++) {
                                Integer col = op.pixelColors.get(row.charAt(c));
                                if (col == null) continue;
                                pixelPaint.setColor(Style.scaleAlpha(col, effAlpha));
                                float px = op.x + c * cell;
                                float py = op.y + r * cell;
                                canvas.drawRect(px, py, px + cell + 0.25f, py + cell + 0.25f, pixelPaint);
                            }
                        }
                    }
                    break;
            }
            if (opSave >= 0) canvas.restoreToCount(opSave);
        }
        canvas.restoreToCount(save);
    }
}
