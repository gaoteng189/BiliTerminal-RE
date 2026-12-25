package com.RobinNotBad.BiliClient.activity.player

import android.content.Intent
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import com.RobinNotBad.BiliClient.R
import com.RobinNotBad.BiliClient.activity.InteractionDebugActivity
import com.RobinNotBad.BiliClient.api.InteractionVideoApi
import com.RobinNotBad.BiliClient.api.PlayerApi
import com.RobinNotBad.BiliClient.model.InteractionVideoData
import com.RobinNotBad.BiliClient.player.DashPreloadManager
import com.RobinNotBad.BiliClient.player.DashRequest
import com.RobinNotBad.BiliClient.ui.appearance.GlassStyle
import com.RobinNotBad.BiliClient.util.CenterThreadPool
import com.RobinNotBad.BiliClient.util.Logu
import com.RobinNotBad.BiliClient.util.MsgUtil
import com.RobinNotBad.BiliClient.util.NetworkPlaybackQuality
import com.RobinNotBad.BiliClient.util.OptionalFeatures
import com.RobinNotBad.BiliClient.util.SettingsKeys
import com.RobinNotBad.BiliClient.util.SharedPreferencesUtil
import com.RobinNotBad.BiliClient.util.UiText

internal fun PlayerActivity.loadInteractionVideo() {
    // 离线包由私有侧从 Intent 里恢复互动状态，不访问互动接口。
    if (OptionalFeatures.loadOfflineInteraction(this)) return
    if (!isOnlineVideo) return
    CenterThreadPool.run {
        try {
            val graphVersion = PlayerApi.getInteractionGraphVersion(aid, cid)
            if (graphVersion > 0) {
                interactionGraphVersion = graphVersion
                Logu.d("互动视频", "检测到互动视频，graph_version: " + interactionGraphVersion + ", cid: " + cid)

                runOnUiThread {
                    questionShown = false
                    currentQuestion = null
                    interactionChoiceLayout?.visibility = View.GONE
                    interactionChoiceLayout?.removeAllViews()
                }

                var edgeId: Long = 0
                if (initialEdgeId > 0) {
                    edgeId = initialEdgeId
                    initialEdgeId = 0
                } else if (interactionData != null && currentEdgeId > 0) {
                    edgeId = currentEdgeId
                }

                interactionData = InteractionVideoApi.getEdgeInfo(aid, null, interactionGraphVersion, edgeId)
                if (interactionData != null) {
                    currentEdgeId = interactionData!!.edgeId
                    Logu.d("互动视频", "成功加载互动视频数据，edge_id: " + currentEdgeId)
                    runOnUiThread { updateDebugButtonVisibility() }
                }
            } else {
                interactionData = null
                currentEdgeId = 0
                runOnUiThread {
                    questionShown = false
                    currentQuestion = null
                    updateDebugButtonVisibility()
                }
            }
        } catch (e: Exception) {
            Logu.e("互动视频", "加载失败: " + e.message)
            e.printStackTrace()
            interactionData = null
            currentEdgeId = 0
            runOnUiThread {
                questionShown = false
                currentQuestion = null
                updateDebugButtonVisibility()
            }
        }
    }
}

internal fun PlayerActivity.updateDebugButtonVisibility() {
    val debugEnabled = SharedPreferencesUtil.getBoolean("player_interaction_debug", false)
    if (debugEnabled && interactionData != null && interactionData!!.hiddenVars != null && !interactionData!!.hiddenVars!!.isEmpty() && !isLiveMode && !isAudioOnlyMode) {
        btn_debug.visibility = layout_top.visibility
        // 刚由 GONE 变 VISIBLE 时还没量过高度，等这一帧布完再贴到左列上方
        if (btn_debug.visibility == View.VISIBLE) {
            btn_debug.post { alignDebugButtonAboveLeftControl() }
        }
    } else {
        btn_debug.visibility = View.GONE
    }
}

internal fun PlayerActivity.checkEndInteractionQuestions() {
    if (interactionData == null || interactionData!!.edges == null ||
        interactionData!!.edges!!.questions == null || questionShown) return

    for (question in interactionData!!.edges!!.questions!!) {
        if (question.type == 0) {
            if (question.choices != null && question.choices!!.isNotEmpty()) {
                for (choice in question.choices!!) {
                    if (choice.isHidden == 1) continue

                    if (choice.condition != null && choice.condition!!.isNotEmpty()) {
                        if (!interactionExpressions.evaluateCondition(choice.condition!!)) continue
                    }

                    handleChoiceSelection(choice)
                    break
                }
            }
            continue
        }
        showInteractionQuestion(question)
    }
}

private fun PlayerActivity.showInteractionQuestion(question: InteractionVideoData.InteractionQuestion) {
    if (questionShown || question.choices == null || question.choices!!.isEmpty()) return

    runOnUiThread {
        questionShown = true
        currentQuestion = question

        if (question.pauseVideo == 1 && isPlaying) {
            ijkPlayer!!.pause()
            isPlaying = false
            btn_control.setImageResource(R.drawable.btn_player_play)
        }

        if (interactionChoiceLayout == null) createInteractionChoiceLayout()

        interactionChoiceLayout!!.removeAllViews()

        for (choice in question.choices!!) {
            if (choice.isHidden == 1) continue

            if (choice.condition != null && choice.condition!!.isNotEmpty()) {
                if (!interactionExpressions.evaluateCondition(choice.condition!!)) continue
            }

            val choiceView = createChoiceView(choice)
            interactionChoiceLayout!!.addView(choiceView)
        }

        if (interactionChoiceLayout!!.childCount > 0) {
            // 私有构建里给手表换成紧凑选项板；公开构建/私有注入不在场时保持原样式。
            OptionalFeatures.styleInteractionChoices(this, interactionChoiceLayout!!)
            interactionChoiceLayout!!.visibility = View.VISIBLE
        }
    }
}

private fun PlayerActivity.createChoiceView(choice: InteractionVideoData.InteractionChoice): TextView {
    val choiceView = LayoutInflater.from(this).inflate(R.layout.cell_interaction_choice, null) as TextView
    choiceView.text = choice.option
    // 玻璃质感：互动选项原是写死粉色按下态的 background_interaction_choice，换成玻璃选项（圆角沿用原件 12dp）
    if (GlassStyle.isEnabled()) {
        choiceView.background = GlassStyle.choiceBackground(this, false, 12f * resources.displayMetrics.density)
    }
    val fontSize = SharedPreferencesUtil.getFloat(
        SettingsKeys.PLAYER_INTERACTION_CHOICE_SIZE,
        SettingsKeys.PLAYER_INTERACTION_CHOICE_SIZE_DEFAULT
    )
    choiceView.textSize = fontSize
    choiceView.setOnClickListener { handleChoiceSelection(choice) }
    return choiceView
}

private fun PlayerActivity.createInteractionChoiceLayout() {
    val rootLayout = findViewById<RelativeLayout>(R.id.root_layout)
    interactionChoiceLayout = LinearLayout(this)
    interactionChoiceLayout!!.orientation = LinearLayout.VERTICAL
    interactionChoiceLayout!!.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL

    val params = RelativeLayout.LayoutParams(
        RelativeLayout.LayoutParams.MATCH_PARENT,
        RelativeLayout.LayoutParams.WRAP_CONTENT
    )
    params.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
    params.setMargins(0, 0, 0, 100)

    interactionChoiceLayout!!.layoutParams = params
    interactionChoiceLayout!!.visibility = View.GONE
    rootLayout.addView(interactionChoiceLayout)
}

private fun PlayerActivity.handleChoiceSelection(choice: InteractionVideoData.InteractionChoice) {
    hideInteractionChoices()

    // 离线包内跳转只读本地文件；私有侧返回 false 时继续原来的在线流程。
    if (OptionalFeatures.handleOfflineInteractionChoice(this, choice)) return

    if (choice.nativeAction != null && choice.nativeAction!!.isNotEmpty()) {
        interactionExpressions.executeNativeAction(choice.nativeAction!!)
    }
    val token = ++vodRouting.navigationToken
    val videoId = aid
    val graph = interactionGraphVersion
    val targetCid = choice.cid
    val edge = choice.id
    CenterThreadPool.run {
        val result = runCatching { InteractionVideoApi.getEdgeInfo(videoId, null, graph, edge) }
        runOnUiThread {
            if (destroyed || isFinishing || videoId != aid || token != vodRouting.navigationToken) return@runOnUiThread
            val newData = result.getOrNull()
            if (newData == null) {
                MsgUtil.showMsg(UiText.of("获取互动视频数据失败"))
                return@runOnUiThread
            }
            if (targetCid > 0 && targetCid != cid) {
                jumpToInteractionPage(targetCid, newData)
            } else {
                interactionData = newData
                currentEdgeId = newData.edgeId
                resumePlaybackIfPaused()
            }
        }
    }
}

private fun PlayerActivity.hideInteractionChoices() {
    runOnUiThread {
        interactionChoiceLayout?.visibility = View.GONE
        questionShown = false
        currentQuestion = null
    }
}

internal fun PlayerActivity.jumpToInteractionPage(targetCid: Long, newData: InteractionVideoData) {
    val token = ++vodRouting.navigationToken
    val source = vodRequest(getTargetQuality()).copy(cid = targetCid)
    val playerData = source.playerData()
    val newPageIndex = cids?.indexOf(targetCid) ?: -1
    DashPreloadManager.prepare(DashRequest.current(source))
    CenterThreadPool.run {
        try {
            PlayerApi.getNativeVod(playerData, false)

            runOnUiThread {
                if (destroyed || isFinishing || token != vodRouting.navigationToken) return@runOnUiThread
                if (newPageIndex >= 0) currentPageIndex = newPageIndex
                isPrepared = false
                isPlaying = false
                pendingExplicitSeekMs = 0L
                pendingInternalResumeMs = -1L
                restoredFromSaveState = false
                video_now = 0
                video_all = 0

                releaseAudioTrack()
                audioTrackUrl = null
                val oldPlayer = ijkPlayer
                ijkPlayer = null
                runCatching { oldPlayer?.stop() }
                releaseIjkPlayerAsync(oldPlayer)
                releaseDanmaku()

                resetDashState()
                cid = targetCid
                video_url = playerData.videoUrl
                // 互动视频跳转换了 cid：候选表整批换新，"已试"记录作废
                videoUrlCandidates = if (playerData.videoUrlCandidates != null) ArrayList(playerData.videoUrlCandidates) else ArrayList()
                videoLineTried.clear()
                playerData.videoUrl?.let { videoLineTried.add(it) }
                danmaku_url = playerData.danmakuUrl
                setPlayerTitle(newData.title)
                videoTitle = newData.title
                currentEdgeId = newData.edgeId

                // 互动视频跳转换了 cid：不重取的话缩略图会一直用上一个分支的时间表
                // （loadSeekThumbIfNeeded 内部按 cid 去重，同一集重复调用不会多发请求）
                loadSeekThumbIfNeeded()

                qnStrList = playerData.qnStrList
                qnValueList = playerData.qnValueList
                vodRouting.quality = VodRouteQuality(playerData.qn, playerData.servedMuxedQn)
                currentQuality = vodRouting.quality.muxedDisplay

                loading_info.visibility = View.VISIBLE
                anim_loading!!.start()
                loading_text0.text = UiText.of("加载互动分P")
                isBuffering = false
                danmakuPausedForBackground = false
                finishWatching = false
                syncKeepScreenOn()
                pauseOnlineTimer()
                progress_history = 0
                subtitleController.resetForInteractionBranch()
                // 同上（#352）：换互动分P 时也把还开着的字幕选择框收起来
                hideAllCards()
                viewPoints = null
                viewPointAdapter = null
                btn_viewpoint.visibility = View.GONE

                interactionData = newData
                currentQuestion = null
                questionShown = false
                interactionChoiceLayout?.visibility = View.GONE
                interactionChoiceLayout?.removeAllViews()

                ijkPlayer = createIjkPlayerOrBail() ?: return@runOnUiThread
                bindDanmakuView()

                setDisplay()

                val sourceGeneration = vodRouting.navigationToken
                layout_control.postDelayed({
                    if (destroyed || sourceGeneration != vodRouting.navigationToken) return@postDelayed
                    CenterThreadPool.run {
                        if (destroyed || sourceGeneration != vodRouting.navigationToken) return@run

                        runOnUiThread {
                            if (destroyed || sourceGeneration != vodRouting.navigationToken) return@runOnUiThread
                            loading_text0.text = UiText.of("装填弹幕中")
                            loading_text1.text = "(≧∇≦)"
                        }

                        loadDanmakuForCurrentSource()

                        if (!destroyed) {
                            subtitleController.applyDefault()
                        }

                        if (!destroyed && isOnlineVideo && aid > 0 && cid > 0) {
                            loadHighEnergyData()
                        }

                        if (!destroyed && isOnlineVideo && aid > 0 && cid > 0 && needViewPoints()) {
                            loadViewPoints()
                        }
                    }
                }, 60)
            }
        } catch (e: Exception) {
            Logu.e("互动视频", "跳转失败 ${e.javaClass.simpleName}")
            runOnUiThread {
                if (!destroyed && !isFinishing && token == vodRouting.navigationToken) MsgUtil.showMsg(UiText.of("切换失败"))
            }
        }
    }
}

private fun PlayerActivity.resumePlaybackIfPaused() {
    runOnUiThread {
        if (currentQuestion != null && currentQuestion!!.pauseVideo == 1 && !isPlaying && !awaitingSpeakerConfirm) {
            ijkPlayer!!.start()
            isPlaying = true
            btn_control.setImageResource(R.drawable.btn_player_pause)
        }
    }
}

private fun PlayerActivity.getTargetQuality(): Int =
    vodRouting.quality.requested.takeIf { it > 0 } ?: startupDefaultQn()

internal fun PlayerActivity.showInteractionDebugDialog() {
    if (interactionData == null || interactionData!!.hiddenVars == null || interactionData!!.hiddenVars!!.isEmpty()) {
        MsgUtil.showMsg(UiText.of("当前没有互动视频变量"))
        return
    }

    InteractionDebugActivity.setInteractionData(interactionData!!)
    val intent = Intent(this, InteractionDebugActivity::class.java)
    startActivity(intent)
}
