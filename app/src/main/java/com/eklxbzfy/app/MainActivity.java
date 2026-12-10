package com.eklxbzfy.app;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;

/** 离线英汉词典（ECDICT）+ 屏幕翻译入口 */
public class MainActivity extends Activity {

	private EditText input;
	private TextView result;
	private Dict dict;

	@Override
	protected void onCreate(Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);
		setContentView(R.layout.activity_main);

		input = (EditText) findViewById(R.id.et_input);
		result = (TextView) findViewById(R.id.tv_result);
		Button search = (Button) findViewById(R.id.btn_search);
		Button overlay = (Button) findViewById(R.id.btn_overlay);

		dict = new Dict(this);
		if (!dict.ready()) {
			result.setText("词库未就绪：assets/ecdict.db 缺失或损坏");
		}

		search.setOnClickListener(new View.OnClickListener() {
			@Override
			public void onClick(View v) {
				doSearch(input.getText().toString());
			}
		});

		Button batch = (Button) findViewById(R.id.btn_batch);
		batch.setOnClickListener(new View.OnClickListener() {
			@Override
			public void onClick(View v) {
				if (!android.os.Environment.isExternalStorageManager()) {
					Toast.makeText(MainActivity.this, "请先授予「所有文件访问」权限", Toast.LENGTH_LONG).show();
					try {
						startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
					} catch (Throwable ignored) { }
					return;
				}
				File root = new File("/sdcard/Download/DSH-Go/ektrans/in");
				if (!root.exists()) {
					Toast.makeText(MainActivity.this, "没有待翻译的目录", Toast.LENGTH_SHORT).show();
					return;
				}
				Intent i = new Intent(MainActivity.this, ImageTranslateActivity.class);
				i.putExtra("dir", root.getAbsolutePath());
				startActivity(i);
			}
		});

		overlay.setOnClickListener(new View.OnClickListener() {
			@Override
			public void onClick(View v) {
				startScreenTranslate();
			}
		});
	}

	private void doSearch(String text) {
		String q = text == null ? "" : text.trim();
		if (q.isEmpty()) {
			result.setText("请输入要查询的内容");
			return;
		}

		// 单个词：直接查
		if (q.indexOf(' ') < 0) {
			Dict.Entry e = dict.lookup(q);
			if (e == null) {
				result.setText("没有找到「" + q + "」");
				return;
			}
			StringBuilder sb = new StringBuilder();
			sb.append(e.word);
			if (!e.phonetic.isEmpty()) sb.append("  /").append(e.phonetic).append('/');
			sb.append("\n\n");
			sb.append(e.translation);
			if (!e.definition.isEmpty()) {
				sb.append("\n\n英英释义：\n").append(e.definition);
			}
			result.setText(sb.toString());
			return;
		}

		// 句子：逐词拆解
		StringBuilder sb = new StringBuilder();
		sb.append("逐词释义（离线：按空格拆词）\n\n");
		String[] words = q.split("[\\s,.;:!?\"()]+");
		int found = 0;
		for (String w : words) {
			if (TextUtils.isEmpty(w)) continue;
			Dict.Entry e = dict.lookup(w);
			if (e == null) {
				sb.append("· ").append(w).append("  —\n");
				continue;
			}
			found++;
			String t = e.translation.replace("\n", "；");
			if (t.length() > 60) t = t.substring(0, 60) + "…";
			sb.append("· ").append(e.word).append("  →  ").append(t).append("\n");
		}
		sb.append("\n命中 ").append(found).append(" / ").append(words.length).append(" 个词");
		result.setText(sb.toString());
	}

	private static final int REQ_CAPTURE = 1001;

	private void startScreenTranslate() {
		if (!android.provider.Settings.canDrawOverlays(this)) {
			Toast.makeText(this, "请先授予「显示在其他应用上层」权限", Toast.LENGTH_LONG).show();
			startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
					android.net.Uri.parse("package:" + getPackageName())));
			return;
		}
		android.media.projection.MediaProjectionManager mpm =
				(android.media.projection.MediaProjectionManager)
						getSystemService(MEDIA_PROJECTION_SERVICE);
		if (mpm == null) {
			Toast.makeText(this, "当前设备不支持屏幕捕获", Toast.LENGTH_SHORT).show();
			return;
		}
		startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
	}

	@Override
	protected void onActivityResult(int req, int res, Intent data) {
		super.onActivityResult(req, res, data);
		if (req == REQ_CAPTURE) {
			if (res != RESULT_OK || data == null) {
				Toast.makeText(this, "已取消屏幕捕获", Toast.LENGTH_SHORT).show();
				return;
			}
			Intent i = new Intent(this, ScreenTranslateService.class);
			i.putExtra(ScreenTranslateService.EXTRA_DATA, data);
			i.putExtra(ScreenTranslateService.EXTRA_CODE, res);
			startForegroundService(i);
			Toast.makeText(this, "屏幕翻译已开启：识别到的英文会就地覆盖中文", Toast.LENGTH_LONG).show();
			moveTaskToBack(true);
		}
	}

	@Override
	protected void onDestroy() {
		super.onDestroy();
		if (dict != null) dict.close();
	}
}
