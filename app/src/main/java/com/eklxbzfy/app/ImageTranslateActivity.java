package com.eklxbzfy.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

import com.google.mlkit.nl.translate.TranslateLanguage;
import com.google.mlkit.nl.translate.Translation;
import com.google.mlkit.nl.translate.Translator;
import com.google.mlkit.nl.translate.TranslatorOptions;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** 批量把目录里的漫画图片翻译成中文图（离线，输出到 <目录>/translated/） */
public class ImageTranslateActivity extends Activity {

	private TextView log;
	private Button start;
	private TextRecognizer latin, ja;
	private Translator enZh, jaZh;
	private final Handler ui = new Handler(Looper.getMainLooper());
	private volatile boolean running;

	@Override
	protected void onCreate(Bundle b) {
		super.onCreate(b);
		setContentView(R.layout.activity_image_translate);
		log = (TextView) findViewById(R.id.tv_log);
		start = (Button) findViewById(R.id.btn_start);

		latin = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
		ja = buildJa();
		enZh = Translation.getClient(new TranslatorOptions.Builder()
				.setSourceLanguage(TranslateLanguage.ENGLISH)
				.setTargetLanguage(TranslateLanguage.CHINESE).build());
		jaZh = Translation.getClient(new TranslatorOptions.Builder()
				.setSourceLanguage(TranslateLanguage.JAPANESE)
				.setTargetLanguage(TranslateLanguage.CHINESE).build());

		String dir = getIntent().getStringExtra("dir");
		if (dir != null) {
			startTranslate(new File(dir));
		}

		start.setOnClickListener(new View.OnClickListener() {
			@Override
			public void onClick(View v) {
				Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
				try { startActivity(i); } catch (Throwable ignored) { }
			}
		});
	}

	private TextRecognizer buildJa() {
		try {
			Class<?> c = Class.forName(
					"com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions$Builder");
			Object opt = c.getMethod("build").invoke(c.getDeclaredConstructor().newInstance());
			if (opt instanceof com.google.mlkit.vision.text.TextRecognizerOptions) {
				return TextRecognition.getClient((com.google.mlkit.vision.text.TextRecognizerOptions) opt);
			}
		} catch (Throwable ignored) { }
		return null;
	}

	private void startTranslate(final File dir) {
		if (running) return;
		running = true;
		append("开始翻译：" + dir);
		new Thread(new Runnable() {
			@Override
			public void run() {
				// 若传入的是父目录（下面还有章节子目录），逐个处理
				File[] subs = dir.listFiles();
				if (subs != null) {
					boolean hasSub = false;
					for (File f : subs) if (f.isDirectory()) { hasSub = true; break; }
					boolean hasImg = false;
					for (File f : subs) {
						String n0 = f.getName().toLowerCase();
						if (n0.endsWith(".jpg") || n0.endsWith(".png") || n0.endsWith(".jpeg")) { hasImg = true; break; }
					}
					if (hasSub && !hasImg) {
						for (File f : subs) if (f.isDirectory()) translateOne(f);
						final String fin0 = "全部完成";
						ui.post(new Runnable() { public void run() { append(fin0); } });
						running = false;
						return;
					}
				}
				translateOne(dir);
				running = false;
			}

			private void translateOne(File dir) {
				File out = new File(dir.getParentFile(), "out/" + dir.getName());
				out.mkdirs();
				File[] files = dir.listFiles();
				if (files == null) { append("目录为空"); return; }
				int done = 0, total = files.length;
				for (File f : files) {
					String n = f.getName().toLowerCase();
					if (!(n.endsWith(".jpg") || n.endsWith(".png") || n.endsWith(".jpeg") || n.endsWith(".webp"))) continue;
					try {
						Bitmap src = BitmapFactory.decodeFile(f.getAbsolutePath());
						if (src == null) continue;
						Bitmap dst = translateImage(src);
						FileOutputStream fos = new FileOutputStream(new File(out, f.getName()));
						dst.compress(Bitmap.CompressFormat.PNG, 95, fos);
						fos.close();
						dst.recycle();
						done++;
						final String msg = "完成 " + done + "/" + total + "：" + f.getName();
						ui.post(new Runnable() { public void run() { append(msg); } });
					} catch (Throwable t) {
						final String msg = "失败 " + f.getName() + "：" + t;
						ui.post(new Runnable() { public void run() { append(msg); } });
					}
				}
				final String fin = "完成：" + dir.getName() + " → " + out.getAbsolutePath();
				ui.post(new Runnable() { public void run() { append(fin); } });
			}
		}).start();
	}

	/** 一张图：OCR → 逐行翻译 → 原位画中文 */
	private Bitmap translateImage(Bitmap src) throws Exception {
		Bitmap big = src;
		float scale = 1f;
		int w = src.getWidth(), h = src.getHeight();
		if (Math.max(w, h) < 1600) {
			scale = 1600f / Math.max(w, h);
			big = Bitmap.createScaledBitmap(src, (int) (w * scale), (int) (h * scale), true);
		}

		List<Text.TextBlock> blocks = recognize(big);
		if (blocks.isEmpty() && ja != null) blocks = recognizeJa(big);

		Bitmap out = big.copy(Bitmap.Config.ARGB_8888, true);
		Canvas c = new Canvas(out);
		Paint bg = new Paint();
		bg.setColor(0xF2000000);
		Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
		tp.setColor(Color.WHITE);

		for (Text.TextBlock blk : blocks) {
			for (Text.Line line : blk.getLines()) {
				String raw = line.getText().trim();
				if (raw.isEmpty()) continue;
				int lang = detectLang(raw);
				if (lang == 0) continue;
				Rect box = line.getBoundingBox();
				if (box == null || box.height() < 6) continue;

				String zh = null;
				try {
					CountDownLatch latch = new CountDownLatch(1);
					final String[] holder = new String[1];
					Translator tr = lang == 2 ? jaZh : enZh;
					tr.translate(raw)
							.addOnSuccessListener(s -> { holder[0] = s; latch.countDown(); })
							.addOnFailureListener(e -> latch.countDown());
					latch.await(12, TimeUnit.SECONDS);
					zh = holder[0];
				} catch (Throwable ignored) { }
				if (zh == null || zh.trim().isEmpty()) continue;

				c.drawRect(box.left, box.top, box.right, box.bottom, bg);
				tp.setTextSize(Math.max(14f, box.height() * 0.72f));
				drawWrapped(c, zh, box, tp);
			}
		}
		if (scale != 1f) {
			Bitmap back = Bitmap.createScaledBitmap(out, w, h, true);
			out.recycle();
			return back;
		}
		return out;
	}

	private void drawWrapped(Canvas c, String text, Rect box, Paint p) {
		int maxWidth = box.width();
		StringBuilder line = new StringBuilder();
		float x = box.left + 4, y = box.top + p.getTextSize();
		for (int i = 0; i < text.length(); i++) {
			line.append(text.charAt(i));
			if (p.measureText(line.toString()) > maxWidth || i == text.length() - 1) {
				c.drawText(line.toString(), x, y, p);
				line.setLength(0);
				y += p.getTextSize() * 1.1f;
				if (y > box.bottom + p.getTextSize()) break;
			}
		}
	}

	private List<Text.TextBlock> recognize(Bitmap bmp) throws Exception {
		final CountDownLatch latch = new CountDownLatch(1);
		final List<Text.TextBlock> out = new ArrayList<Text.TextBlock>();
		latin.process(InputImage.fromBitmap(bmp, 0))
				.addOnSuccessListener(t -> { out.addAll(t.getTextBlocks()); latch.countDown(); })
				.addOnFailureListener(e -> latch.countDown());
		latch.await(20, TimeUnit.SECONDS);
		return out;
	}

	private List<Text.TextBlock> recognizeJa(Bitmap bmp) throws Exception {
		final CountDownLatch latch = new CountDownLatch(1);
		final List<Text.TextBlock> out = new ArrayList<Text.TextBlock>();
		ja.process(InputImage.fromBitmap(bmp, 0))
				.addOnSuccessListener(t -> { out.addAll(t.getTextBlocks()); latch.countDown(); })
				.addOnFailureListener(e -> latch.countDown());
		latch.await(20, TimeUnit.SECONDS);
		return out;
	}

	private static int detectLang(String s) {
		int latin = 0, kana = 0, cjk = 0;
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) latin++;
			else if (c >= 0x3040 && c <= 0x30FF) kana++;
			else if (c >= 0x4E00 && c <= 0x9FFF) cjk++;
		}
		if (kana >= 1) return 2;
		if (latin >= 3 && cjk == 0) return 1;
		return 0;
	}

	private void append(String s) {
		log.append(s + "\n");
	}

	@Override
	protected void onDestroy() {
		super.onDestroy();
		try { latin.close(); } catch (Throwable ignored) { }
		try { if (ja != null) ja.close(); } catch (Throwable ignored) { }
		try { enZh.close(); } catch (Throwable ignored) { }
		try { jaZh.close(); } catch (Throwable ignored) { }
	}
}
