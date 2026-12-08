package com.eklxbzfy.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * 屏幕翻译：MediaProjection 截屏 → ML Kit OCR → 离线词典 → 原位置悬浮覆盖中文
 */
public class ScreenTranslateService extends Service {

	static final String EXTRA_DATA = "data";
	static final String EXTRA_CODE = "code";

	private MediaProjection projection;
	private VirtualDisplay display;
	private ImageReader reader;
	private final HandlerThread thread = new HandlerThread("ocr");
	private Handler handler;
	private WindowManager wm;
	private FrameLayout overlay;
	private TextRecognizer recognizer;
	private Dict dict;
	private int width, height, density;
	private long lastCapture;
	private volatile boolean requested;   // 只有点击悬浮球才抓帧
	private final List<View> covers = new ArrayList<View>();

	@Override
	public void onCreate() {
		super.onCreate();
		thread.start();
		handler = new Handler(thread.getLooper());
		wm = (WindowManager) getSystemService(WINDOW_SERVICE);
		recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
		// 日文识别器用反射构造，避免不同 ML Kit 版本构造器差异导致编译失败
		recognizerJa = buildJaRecognizer();
		preloadModels();
		initTranslator();
		initJaTranslator();

		dict = new Dict(this);
		startForegroundNotice();
	}

	private void startForegroundNotice() {
		String ch = "screen_translate";
		if (Build.VERSION.SDK_INT >= 26) {
			NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
			nm.createNotificationChannel(new NotificationChannel(ch, "屏幕翻译",
					NotificationManager.IMPORTANCE_LOW));
			Notification n = new Notification.Builder(this, ch)
					.setContentTitle("屏幕翻译运行中")
					.setContentText("点击悬浮层可停止")
					.setSmallIcon(android.R.drawable.ic_menu_view)
					.build();
			// Android 10+ 必须声明前台服务类型，否则 Android 14 会抛异常
			startForeground(1, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
		}
	}

	@Override
	public int onStartCommand(Intent intent, int flags, int startId) {
		if (intent != null && intent.hasExtra(EXTRA_DATA)) {
			int code = intent.getIntExtra(EXTRA_CODE, 0);
			Intent data = intent.getParcelableExtra(EXTRA_DATA);
			startProjection(code, data);
		}
		return START_STICKY;
	}

	private void startProjection(int code, Intent data) {
		MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
		if (mpm == null || data == null) return;
		projection = mpm.getMediaProjection(code, data);
		if (projection == null) return;

		// Android 14+：必须先注册回调，否则 createVirtualDisplay 抛 IllegalStateException
		projection.registerCallback(new MediaProjection.Callback() {
			@Override
			public void onStop() {
				stopSelf();
			}
		}, handler);

		updateSize();
		createDisplay();

		showOverlay();
	}

	/** 按当前屏幕实际尺寸（含横竖屏）刷新 width/height */
	private void updateSize() {
		try {
			android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
			android.view.Display d = wm.getDefaultDisplay();
			d.getRealMetrics(dm);
			width = dm.widthPixels;
			height = dm.heightPixels;
			density = dm.densityDpi;
		} catch (Throwable t) {
			DisplayMetrics dm = getResources().getDisplayMetrics();
			width = dm.widthPixels;
			height = dm.heightPixels;
			density = dm.densityDpi;
		}
	}

	private int displayW, displayH;

	private void createDisplay() {
		releaseDisplay();
		displayW = width;
		displayH = height;
		reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
		display = projection.createVirtualDisplay("screen", width, height, density,
				DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, handler);

		reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
			@Override
			public void onImageAvailable(ImageReader r) {
				Image img = r.acquireLatestImage();
				if (img == null) return;
				if (!requested) {                 // 用户没点「译」，不抓
					img.close();
					return;
				}
				requested = false;
				Bitmap bmp = toBitmap(img);
				img.close();
				if (bmp != null) recognize(bmp);
			}
		}, handler);
	}

	private void releaseDisplay() {
		try { if (display != null) display.release(); } catch (Throwable ignored) { }
		try { if (reader != null) reader.close(); } catch (Throwable ignored) { }
		display = null;
		reader = null;
	}

	private Bitmap toBitmap(Image img) {
		try {
			Image.Plane plane = img.getPlanes()[0];
			ByteBuffer buf = plane.getBuffer();
			int pixelStride = plane.getPixelStride();
			int rowStride = plane.getRowStride();
			int rowPadding = rowStride - pixelStride * width;
			Bitmap bmp = Bitmap.createBitmap(width + rowPadding / pixelStride, height,
					Bitmap.Config.ARGB_8888);
			bmp.copyPixelsFromBuffer(buf);
			return Bitmap.createBitmap(bmp, 0, 0, width, height);
		} catch (Throwable t) {
			return null;
		}
	}

	/** 放大 2 倍再识别，小字号识别率提升明显 */
	private Bitmap preprocess(Bitmap src) {
		try {
			int w = src.getWidth(), h = src.getHeight();
			float scale = 2f;
			float maxSide = Math.max(w, h) * scale;
			if (maxSide > 2600f) scale = 2600f / Math.max(w, h);
			if (scale < 1.2f) return src;
			ocrScale = scale;
			return Bitmap.createScaledBitmap(src, (int) (w * scale), (int) (h * scale), true);
		} catch (Throwable t) {
			return src;
		}
	}

	private void recognize(Bitmap raw) {
		final Bitmap bmp = preprocess(raw);
		InputImage image = InputImage.fromBitmap(bmp, 0);
		recognizer.process(image)
				.addOnSuccessListener(new com.google.android.gms.tasks.OnSuccessListener<Text>() {
					@Override
					public void onSuccess(Text latin) {
						recognizeJapanese(bmp, latin);
					}
				})
				.addOnFailureListener(new com.google.android.gms.tasks.OnFailureListener() {
					@Override
					public void onFailure(Exception e) {
					}
				});
	}

	private void recognizeJapanese(final Bitmap bmp, final Text latin) {
		if (recognizerJa == null) {
			render(latin, null, bmp, 0);
			return;
		}
		recognizerJa.process(InputImage.fromBitmap(bmp, 0))
				.addOnSuccessListener(new com.google.android.gms.tasks.OnSuccessListener<Text>() {
					@Override
					public void onSuccess(Text ja0) {
						android.util.Log.d("EKLX", "latin=" + countLines(latin) + " ja=" + countLines(ja0));
						if (countLines(ja0) >= 2) {
							render(latin, ja0, bmp, 0);
						} else {
							tryRotated(bmp, latin, ja0, 90);
						}
					}
				})
				.addOnFailureListener(new com.google.android.gms.tasks.OnFailureListener() {
					@Override
					public void onFailure(Exception e) {
						render(latin, null, bmp, 0);
					}
				});
	}

	/** 竖排日文：把画面转 90° / 270° 再识别一次，取识别行数最多的结果 */
	private void tryRotated(final Bitmap bmp, final Text latin, final Text best, final int deg) {
		final Bitmap rot = rotateBitmap(bmp, deg);
		recognizerJa.process(InputImage.fromBitmap(rot, 0))
				.addOnSuccessListener(new com.google.android.gms.tasks.OnSuccessListener<Text>() {
					@Override
					public void onSuccess(Text ja) {
						int n0 = countLines(best), n1 = countLines(ja);
						android.util.Log.d("EKLX", "rotate " + deg + " -> " + n1 + " lines");
						if (n1 > n0) {
							render(latin, ja, bmp, deg);
						} else if (deg == 90 && n0 < 2) {
							tryRotated(bmp, latin, best, 270);
						} else {
							render(latin, best, bmp, 0);
						}
					}
				})
				.addOnFailureListener(new com.google.android.gms.tasks.OnFailureListener() {
					@Override
					public void onFailure(Exception e) {
						render(latin, best, bmp, 0);
					}
				});
	}

	private static int countLines(Text t) {
		if (t == null) return 0;
		int n = 0;
		for (Text.TextBlock b : t.getTextBlocks()) n += b.getLines().size();
		return n;
	}

	private static Bitmap rotateBitmap(Bitmap src, int deg) {
		try {
			android.graphics.Matrix m = new android.graphics.Matrix();
			m.postRotate(deg);
			return Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
		} catch (Throwable t) {
			return src;
		}
	}

	/** 旋转图里的框映射回原图坐标 */
	private static android.graphics.Rect unrotate(android.graphics.Rect r, int deg, int srcW, int srcH) {
		if (deg == 0) return r;
		if (deg == 90) {   // 顺时针 90：原(x,y) -> 旋转(H-1-y, x)
			return new android.graphics.Rect(r.top, srcH - 1 - r.right, r.bottom, srcH - 1 - r.left);
		}
		if (deg == 270) {  // 逆时针 90：原(x,y) -> 旋转(y, W-1-x)
			return new android.graphics.Rect(srcW - 1 - r.bottom, r.left, srcW - 1 - r.top, r.right);
		}
		return r;
	}

	private void render(Text latin, Text ja, Bitmap bmp, int jaRotate) {
		if (overlay == null) return;
		for (View v : covers) overlay.removeView(v);
		covers.clear();

		int[] origin = new int[2];
		overlay.getLocationOnScreen(origin);
		final int ox = origin[0];
		final int oy = origin[1];
		final float sc = ocrScale > 0 ? ocrScale : 1f;

		java.util.Set<String> done = new java.util.HashSet<String>();
		for (Text src : new Text[]{latin, ja}) {
		if (src == null) continue;
		for (Text.TextBlock block : src.getTextBlocks()) {
			for (final Text.Line line : block.getLines()) {
				final String raw = line.getText().trim();
				if (raw.isEmpty()) continue;
				if (!done.add(raw)) continue;        // 两个识别器去重
				final int lang = detectLang(raw, src == ja);   // 1=英 2=日 0=其他
				android.util.Log.d("EKLX", "line[" + (src == ja ? "ja" : "latin") + "] lang=" + lang + " : " + raw);
				if (lang == 0) continue;

				android.graphics.Rect box = line.getBoundingBox();
				if (box == null || box.height() < 5) continue;
				if (src == ja && jaRotate != 0) {
					box = unrotate(box, jaRotate, bmp.getWidth(), bmp.getHeight());
					if (box.width() <= 0 || box.height() <= 0) continue;
				}

				final android.graphics.Rect fbox = box;
				String cached = cache.get(raw);
				if (cached != null) {
					addCover(cached, fbox, ox, oy, sc);
					continue;
				}

				com.google.mlkit.nl.translate.Translator tr = lang == 2 ? jaTranslator : translator;
				if (tr == null) continue;
				tr.translate(raw)
						.addOnSuccessListener(new com.google.android.gms.tasks.OnSuccessListener<String>() {
							@Override
							public void onSuccess(String zh) {
								if (zh == null) return;
								String clean = clean(zh);
								if (clean.isEmpty()) return;
								cache.put(raw, clean);
								addCover(clean, fbox, ox, oy, sc);
							}
						});
			}
		}
		}
	}

	/** 1=英文 2=日文 0=其它（中文/符号/代码） */
	private static int detectLang(String s, boolean fromJapaneseRecognizer) {
		int latin = 0, kana = 0, cjk = 0, other = 0;
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) latin++;
			else if (c >= 0x3040 && c <= 0x30FF) kana++;
			else if (c >= 0x4E00 && c <= 0x9FFF) cjk++;
			else other++;
		}
		if (kana >= 1) return 2;                 // 有假名 → 日文
		if (latin >= 3 && cjk == 0) return 1;    // 纯英文
		// 日文识别器给出的纯汉字行（如「設定」「開始」）也按日文处理
		if (fromJapaneseRecognizer && cjk > 0) return 2;
		return 0;
	}

	/** 清理译文：去多余空格、统一标点 */
	private static String clean(String s) {
		String t = s == null ? "" : s.trim();
		t = t.replaceAll("[ \t]{2,}", " ");
		t = t.replace(" ,", "，").replace(" .", "。");
		return t;
	}

	private void addCover(String zh, android.graphics.Rect box, int ox, int oy, float sc) {
		if (overlay == null) return;
		TextView tv = new TextView(this);
		tv.setText(zh);
		float size = (box.height() / sc) / density * 0.42f;
		tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, Math.max(9f, Math.min(16f, size)));
		tv.setTextColor(Color.WHITE);
		tv.setBackgroundColor(0xF2000000);
		tv.setPadding(6, 2, 6, 2);
		tv.setMaxLines(3);

		FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
				Math.min(Math.max((int) (box.width() / sc * 1.15f), dp(60)), width),
				FrameLayout.LayoutParams.WRAP_CONTENT);
		lp.leftMargin = Math.max(0, (int) (box.left / sc) - ox);
		lp.topMargin = Math.max(0, (int) (box.top / sc) - oy);
		overlay.addView(tv, lp);
		covers.add(tv);
	}

	private com.google.mlkit.nl.translate.Translator translator;   // en→zh
	private com.google.mlkit.nl.translate.Translator jaTranslator; // ja→zh
	private TextRecognizer recognizerJa;
	private float ocrScale = 1f;

	private final java.util.Map<String, String> cache =
			new java.util.HashMap<String, String>();

	/** 首次启动把 assets 里内置的翻译模型复制到 ML Kit 的模型目录 */
	private void preloadModels() {
		try {
			final File target = new File(getNoBackupFilesDir(),
					"com.google.mlkit.translate.models");
			if (target.exists()) {
				String[] has = target.list();
				if (has != null && has.length > 0) return;   // 已经装过
			}
			target.mkdirs();
			new Thread(new Runnable() {
				@Override
				public void run() {
					try {
						copyAssetDir("mlmodels", target);
					} catch (Throwable ignored) { }
				}
			}).start();
		} catch (Throwable ignored) { }
	}

	private void copyAssetDir(String assetPath, File dest) throws Exception {
		String[] children = getAssets().list(assetPath);
		if (children == null || children.length == 0) {
			// 是文件
			dest.getParentFile().mkdirs();
			InputStream in = getAssets().open(assetPath);
			FileOutputStream out = new FileOutputStream(dest);
			byte[] buf = new byte[1 << 16];
			int n;
			while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
			out.close();
			in.close();
			return;
		}
		dest.mkdirs();
		for (String c : children) {
			copyAssetDir(assetPath + "/" + c, new File(dest, c));
		}
	}

	private void initJaTranslator() {
		try {
			com.google.mlkit.nl.translate.TranslatorOptions opts =
					new com.google.mlkit.nl.translate.TranslatorOptions.Builder()
							.setSourceLanguage(com.google.mlkit.nl.translate.TranslateLanguage.JAPANESE)
							.setTargetLanguage(com.google.mlkit.nl.translate.TranslateLanguage.CHINESE)
							.build();
			jaTranslator = com.google.mlkit.nl.translate.Translation.getClient(opts);
			jaTranslator.downloadModelIfNeeded();
		} catch (Throwable ignored) {
		}
	}

	/** 反射构造日文识别器；不可用时返回 null，只走拉丁识别 */
	private TextRecognizer buildJaRecognizer() {
		try {
			Class<?> builderCls = Class.forName(
					"com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions$Builder");
			Object builder = builderCls.getDeclaredConstructor().newInstance();
			Object options = builderCls.getMethod("build").invoke(builder);
			if (options instanceof TextRecognizerOptions) {
				return TextRecognition.getClient((TextRecognizerOptions) options);
			}
		} catch (Throwable t) {
			android.util.Log.w("EKLX", "日文识别器不可用: " + t);
		}
		return null;
	}

	private void initTranslator() {
		try {
			com.google.mlkit.nl.translate.TranslatorOptions opts =
					new com.google.mlkit.nl.translate.TranslatorOptions.Builder()
							.setSourceLanguage(com.google.mlkit.nl.translate.TranslateLanguage.ENGLISH)
							.setTargetLanguage(com.google.mlkit.nl.translate.TranslateLanguage.CHINESE)
							.build();
			translator = com.google.mlkit.nl.translate.Translation.getClient(opts);
			translator.downloadModelIfNeeded()
					.addOnFailureListener(new com.google.android.gms.tasks.OnFailureListener() {
						@Override
						public void onFailure(Exception e) {
						}
					});
		} catch (Throwable ignored) {
		}
	}

	/** 单词翻译：取词典第一条释义里最靠前的一段 */
	private String lookupWord(String word) {
		String w = word.replaceAll("[^A-Za-z'-]", "");
		if (w.length() < 2) return null;
		Dict.Entry e = dict.lookup(w);
		if (e == null) return null;
		String t = e.translation;
		if (t == null || t.isEmpty()) return null;
		t = t.replace("\\n", "\n").replace("\n", "\n");
		String[] parts = t.split("[\n;；]");
		for (String part : parts) {
			String p2 = part.trim();
			if (p2.isEmpty()) continue;
			// 去掉词性前缀，只留中文
			p2 = p2.replaceAll("^(n|v|vt|vi|a|ad|adv|prep|conj|pron|num|art|int|interj|aux|abbr)\\.\\s*", "");
			if (p2.length() > 0) return p2.length() > 10 ? p2.substring(0, 10) + "…" : p2;
		}
		return null;
	}

	private String translate(String text) {
		String t = text.trim();
		if (t.isEmpty()) return null;
		if (t.indexOf(' ') < 0) {
			Dict.Entry e = dict.lookup(t);
			return e == null ? null : firstLine(e.translation);
		}
		StringBuilder sb = new StringBuilder();
		int shown = 0;
		for (String w : t.split("[\\s,.;:!?\"()]+")) {
			if (w.isEmpty()) continue;
			Dict.Entry e = dict.lookup(w);
			if (e == null) continue;
			if (shown > 0) sb.append(' ');
			sb.append(firstLine(e.translation));
			if (++shown >= 8) break;
		}
		return shown == 0 ? null : sb.toString();
	}

	/** 判断文本块是否以英文为主（字母占比高、几乎不含 CJK） */
	private static boolean isMostlyEnglish(String s) {
		int letters = 0, cjk = 0, digits = 0, other = 0;
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) letters++;
			else if (c >= 0x4E00 && c <= 0x9FFF) cjk++;
			else if (c >= '0' && c <= '9') digits++;
			else other++;
		}
		if (letters < 3) return false;
		if (cjk > 0) return false;
		return letters * 2 >= other + digits;
	}

	private static String firstLine(String s) {
		if (s == null) return "";
		int i = s.indexOf('\n');
		String r = i < 0 ? s : s.substring(0, i);
		return r.length() > 40 ? r.substring(0, 40) + "…" : r;
	}

	private void showOverlay() {
		if (overlay != null) return;
		overlay = new FrameLayout(this);
		overlay.setBackgroundColor(Color.TRANSPARENT);

		// 悬浮球：点击立即翻译一次，拖动可移动，长按结束翻译
		showBall();

		WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
				WindowManager.LayoutParams.MATCH_PARENT,
				WindowManager.LayoutParams.MATCH_PARENT,
				Build.VERSION.SDK_INT >= 26
						? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
						: WindowManager.LayoutParams.TYPE_PHONE,
				WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
						| WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
						| WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
				PixelFormat.TRANSLUCENT);
		lp.gravity = Gravity.TOP | Gravity.START;
		wm.addView(overlay, lp);
	}

	private View ball;

	private void showBall() {
		if (ball != null) return;
		final TextView b = new TextView(this);
		b.setText("译");
		b.setTextColor(Color.WHITE);
		b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
		b.setGravity(Gravity.CENTER);
		b.setBackgroundColor(0xE6409EFF);
		b.setAlpha(0.85f);

		final WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
				dp(52), dp(52),
				Build.VERSION.SDK_INT >= 26
						? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
						: WindowManager.LayoutParams.TYPE_PHONE,
				WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
						| WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
				PixelFormat.TRANSLUCENT);
		lp.gravity = Gravity.TOP | Gravity.START;
		lp.x = getResources().getDisplayMetrics().widthPixels - dp(72);
		lp.y = getResources().getDisplayMetrics().heightPixels / 2;

		b.setOnTouchListener(new View.OnTouchListener() {
			private int startX, startY;
			private float downX, downY;
			private boolean moved;

			@Override
			public boolean onTouch(View v, android.view.MotionEvent e) {
				switch (e.getActionMasked()) {
					case android.view.MotionEvent.ACTION_DOWN:
						startX = lp.x;
						startY = lp.y;
						downX = e.getRawX();
						downY = e.getRawY();
						moved = false;
						return true;
					case android.view.MotionEvent.ACTION_MOVE:
						int dx = (int) (e.getRawX() - downX);
						int dy = (int) (e.getRawY() - downY);
						if (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6)) moved = true;
						lp.x = startX + dx;
						lp.y = startY + dy;
						try { wm.updateViewLayout(b, lp); } catch (Throwable ignored) { }
						return true;
					case android.view.MotionEvent.ACTION_UP:
						if (!moved) captureOnce();
						return true;
				}
				return false;
			}
		});
		b.setOnLongClickListener(new View.OnLongClickListener() {
			@Override
			public boolean onLongClick(View v) {
				stopSelf();
				return true;
			}
		});

		try {
			wm.addView(b, lp);
			ball = b;
		} catch (Throwable ignored) { }
	}

	/** 点击「译」：先清掉上一次的覆盖，再抓一帧翻译 */
	private void captureOnce() {
		try {
			if (overlay != null) {
				for (View v : covers) overlay.removeView(v);
				covers.clear();
			}
			// 横竖屏切换后需要按新尺寸重建捕获
			updateSize();
			if (width != displayW || height != displayH) createDisplay();
			requested = true;
		} catch (Throwable ignored) { }
	}

	private int dp(int v) {
		return (int) (v * getResources().getDisplayMetrics().density);
	}

	@Override
	public void onDestroy() {
		super.onDestroy();
		try { if (ball != null && wm != null) wm.removeView(ball); } catch (Throwable ignored) { }
		try { if (overlay != null && wm != null) wm.removeView(overlay); } catch (Throwable ignored) { }
		try { if (display != null) display.release(); } catch (Throwable ignored) { }
		try { if (reader != null) reader.close(); } catch (Throwable ignored) { }
		try { if (projection != null) projection.stop(); } catch (Throwable ignored) { }
		try { if (dict != null) dict.close(); } catch (Throwable ignored) { }
		thread.quitSafely();
	}

	@Override
	public IBinder onBind(Intent intent) {
		return null;
	}
}
