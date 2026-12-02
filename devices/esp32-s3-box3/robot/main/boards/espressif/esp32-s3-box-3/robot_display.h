#pragma once

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <initializer_list>
#include <string>

#include <esp_wifi.h>

#include "application.h"
#include "assets/lang_config.h"
#include "audio_codec.h"
#include "board.h"
#include "display/lcd_display.h"
#include "robot_eye_model.h"
#include "settings.h"

// BOX-3 robot face: completely text-free during normal standby/listening/thinking/speaking
// using acoustic listening wings, thinking wave dots, and a speaking EQ waveform.
// System alerts/OTA and optional subtitles remain supported, and a pull-down quick panel
// exposes Wi-Fi signal strength, volume, brightness, and subtitle mode.
class RobotDisplay : public SpiLcdDisplay {
public:
    enum class SubtitleMode : uint8_t {
        Off = 0,
        AsrOnly = 1,
        All = 2,
    };

    using SpiLcdDisplay::SpiLcdDisplay;

    ~RobotDisplay() override {
        DisplayLockGuard lock(this);
        if (timer_) {
            lv_timer_delete(timer_);
            timer_ = nullptr;
        }
    }

    void SetupUI() override {
        if (setup_ui_called_) {
            return;
        }
        SpiLcdDisplay::SetupUI();
        DisplayLockGuard lock(this);

        {
            Settings ui_settings("robot_ui", false);
            int saved_mode = ui_settings.GetInt("subtitle_mode", 0);
            if (saved_mode >= 0 && saved_mode <= 2) {
                subtitle_mode_ = static_cast<SubtitleMode>(saved_mode);
            }
            Settings disp_settings("display", false);
            int saved_brightness = disp_settings.GetInt("brightness", 75);
            active_brightness_ = static_cast<uint8_t>(std::clamp(saved_brightness, 10, 100));
        }

        // Hide status-bar icons and state labels so the robot face stays completely clean.
        lv_obj_add_flag(top_bar_, LV_OBJ_FLAG_HIDDEN);
        lv_obj_add_flag(status_label_, LV_OBJ_FLAG_HIDDEN);
        lv_obj_add_flag(emoji_label_, LV_OBJ_FLAG_HIDDEN);
        lv_obj_add_flag(emoji_image_, LV_OBJ_FLAG_HIDDEN);
        lv_obj_remove_flag(emoji_box_, LV_OBJ_FLAG_SCROLLABLE);
        lv_obj_remove_flag(emoji_box_, LV_OBJ_FLAG_CLICKABLE);
        lv_obj_set_style_border_width(emoji_box_, 1, 0);
        lv_obj_set_style_border_color(emoji_box_, lv_color_hex(0x254754), 0);
        lv_obj_set_style_bg_color(emoji_box_, lv_color_hex(0x0C1922), 0);
        lv_obj_set_style_bg_opa(emoji_box_, LV_OPA_COVER, 0);

        for (int i = 0; i < 2; ++i) {
            eye_[i] = lv_obj_create(emoji_box_);
            lv_obj_remove_style_all(eye_[i]);
            lv_obj_remove_flag(eye_[i], LV_OBJ_FLAG_SCROLLABLE);
            lv_obj_remove_flag(eye_[i], LV_OBJ_FLAG_CLICKABLE);
            lv_obj_set_style_bg_opa(eye_[i], LV_OPA_COVER, 0);
            lv_obj_set_style_radius(eye_[i], 14, 0);

            top_lid_[i] = lv_obj_create(emoji_box_);
            lv_obj_remove_style_all(top_lid_[i]);
            lv_obj_remove_flag(top_lid_[i], LV_OBJ_FLAG_SCROLLABLE);
            lv_obj_remove_flag(top_lid_[i], LV_OBJ_FLAG_CLICKABLE);
            lv_obj_set_style_bg_color(top_lid_[i], lv_color_hex(0x0C1922), 0);
            lv_obj_set_style_bg_opa(top_lid_[i], LV_OPA_COVER, 0);
            lv_obj_add_flag(top_lid_[i], LV_OBJ_FLAG_HIDDEN);

            bottom_lid_[i] = lv_obj_create(emoji_box_);
            lv_obj_remove_style_all(bottom_lid_[i]);
            lv_obj_remove_flag(bottom_lid_[i], LV_OBJ_FLAG_SCROLLABLE);
            lv_obj_remove_flag(bottom_lid_[i], LV_OBJ_FLAG_CLICKABLE);
            lv_obj_set_style_bg_color(bottom_lid_[i], lv_color_hex(0x0C1922), 0);
            lv_obj_set_style_bg_opa(bottom_lid_[i], LV_OPA_COVER, 0);
            lv_obj_add_flag(bottom_lid_[i], LV_OBJ_FLAG_HIDDEN);
        }

        lv_obj_set_height(status_bar_, 28);
        lv_obj_set_style_pad_all(status_bar_, 0, 0);
        lv_obj_set_width(status_label_, 300);
        lv_obj_set_width(notification_label_, 300);

        lv_obj_set_height(bottom_bar_, 38);
        lv_obj_set_style_pad_all(bottom_bar_, 0, 0);
        lv_obj_remove_flag(bottom_bar_, LV_OBJ_FLAG_SCROLLABLE);
        lv_obj_set_width(chat_message_label_, 296);
        lv_label_set_long_mode(chat_message_label_, LV_LABEL_LONG_MODE_DOTS);

        ApplyPalette();
        SetupVisualIndicators();
        UpdateFaceLayout();
        SetupTouchLayer();
        SetupQuickPanel();

        started_at_ = lv_tick_get();
        last_activity_tick_ = started_at_;
        DrawFrame();
        timer_ = lv_timer_create(
            [](lv_timer_t* timer) {
                static_cast<RobotDisplay*>(lv_timer_get_user_data(timer))->DrawFrame();
            },
            50, this);
        ESP_LOGI("RobotDisplay", "Aura face initialized (%dx%d)", width(), height());
    }

    void SetTheme(Theme* theme) override {
        SpiLcdDisplay::SetTheme(theme);
        if (timer_) {
            DisplayLockGuard lock(this);
            ApplyPalette();
        }
    }

    void SetStatus(const char* status) override {
        SpiLcdDisplay::SetStatus(status);
        DisplayLockGuard lock(this);
        if (status_label_) {
            lv_obj_add_flag(status_label_, LV_OBJ_FLAG_HIDDEN);
        }
        using eyes::Mood;
        if (std::strcmp(status, Lang::Strings::LISTENING) == 0) {
            mood_ = Mood::Listening;
            has_reaction_ = false;
            NoteActivityLocked();
        } else if (std::strcmp(status, Lang::Strings::SPEAKING) == 0) {
            mood_ = Mood::Speaking;
            has_reaction_ = false;
            NoteActivityLocked();
        } else if (std::strcmp(status, Lang::Strings::CONNECTING) == 0) {
            mood_ = Mood::Thinking;
            has_reaction_ = false;
            NoteActivityLocked();
        } else {
            mood_ = Mood::Idle;
        }
    }

    void SetChatMessage(const char* role, const char* content) override {
        if (!setup_ui_called_ || !role) {
            SpiLcdDisplay::SetChatMessage(role, content);
            return;
        }
        const bool system = std::strcmp(role, "system") == 0;
        const bool user = std::strcmp(role, "user") == 0;
        const bool assistant = std::strcmp(role, "assistant") == 0;
        const bool non_empty = content && *content;

        if (user) {
            DisplayLockGuard lock(this);
            mood_ = eyes::Mood::Thinking;
            has_reaction_ = false;
            NoteActivityLocked();
        } else if (assistant || (system && non_empty)) {
            DisplayLockGuard lock(this);
            NoteActivityLocked();
        }

        const char* visible_content = "";
        if (system) {
            visible_content = content ? content : "";
        } else if (user) {
            visible_content = (subtitle_mode_ != SubtitleMode::Off && non_empty) ? content : "";
        } else if (assistant) {
            visible_content = (subtitle_mode_ == SubtitleMode::All && non_empty) ? content : "";
        } else {
            visible_content = content ? content : "";
        }

        last_message_is_system_ = system && non_empty;
        SpiLcdDisplay::SetChatMessage(role, visible_content);

        DisplayLockGuard lock(this);
        lv_label_set_long_mode(chat_message_label_, system ? LV_LABEL_LONG_MODE_SCROLL_CIRCULAR
                                                           : LV_LABEL_LONG_MODE_DOTS);
        UpdateFaceLayout();
    }

    bool SetEmotion(const char* emotion) override {
        if (!setup_ui_called_ || !emotion) {
            return setup_ui_called_;
        }
        return true;
    }

    void SetSubtitleMode(SubtitleMode mode, bool persist = true) {
        if (persist) {
            Settings ui_settings("robot_ui", true);
            ui_settings.SetInt("subtitle_mode", static_cast<int>(mode));
        }
        DisplayLockGuard lock(this);
        subtitle_mode_ = mode;
        if (mode == SubtitleMode::Off && !last_message_is_system_ && chat_message_label_ && bottom_bar_) {
            lv_label_set_text(chat_message_label_, "");
            lv_obj_add_flag(bottom_bar_, LV_OBJ_FLAG_HIDDEN);
        }
        UpdateFaceLayout();
        UpdateSubtitleButtonsLocked();
    }

    bool SetSubtitleMode(const std::string& mode_name, bool persist = true) {
        if (mode_name == "off") {
            SetSubtitleMode(SubtitleMode::Off, persist);
            return true;
        }
        if (mode_name == "asr") {
            SetSubtitleMode(SubtitleMode::AsrOnly, persist);
            return true;
        }
        if (mode_name == "all") {
            SetSubtitleMode(SubtitleMode::All, persist);
            return true;
        }
        return false;
    }

    SubtitleMode subtitle_mode() const { return subtitle_mode_; }

private:
    static constexpr uint32_t IDLE_DIM_DELAY_MS = 45000;
    static constexpr uint8_t DIM_BRIGHTNESS = 12;
    static constexpr uint32_t PANEL_AUTO_CLOSE_MS = 6000;

    static bool IsChinese() { return std::strncmp(Lang::CODE, "zh-", 3) == 0; }

    void ApplyPalette() {
        const auto background = lv_color_hex(0x071016);
        lv_obj_set_style_bg_color(lv_screen_active(), background, 0);
        lv_obj_set_style_bg_image_src(container_, nullptr, 0);
        lv_obj_set_style_bg_color(container_, background, 0);
        lv_obj_set_style_bg_color(bottom_bar_, background, 0);
        lv_obj_set_style_bg_opa(top_bar_, LV_OPA_TRANSP, 0);
        for (auto* label : {network_label_, mute_label_, battery_label_,
                            notification_label_, chat_message_label_}) {
            lv_obj_set_style_text_color(label, lv_color_hex(0xCEDFE6), 0);
        }
    }

    void SetupVisualIndicators() {
        lv_obj_t* screen = lv_screen_active();

        // Listening acoustic wings (2 vertical bars per side outside emoji_box_)
        for (int i = 0; i < 4; ++i) {
            ear_bar_[i] = lv_obj_create(screen);
            lv_obj_remove_style_all(ear_bar_[i]);
            lv_obj_remove_flag(ear_bar_[i], LV_OBJ_FLAG_SCROLLABLE);
            lv_obj_remove_flag(ear_bar_[i], LV_OBJ_FLAG_CLICKABLE);
            lv_obj_set_style_radius(ear_bar_[i], 3, 0);
            lv_obj_set_style_bg_opa(ear_bar_[i], LV_OPA_COVER, 0);
            lv_obj_add_flag(ear_bar_[i], LV_OBJ_FLAG_HIDDEN);
        }

        // Bottom motion indicator container (Thinking dots & Speaking EQ waveform)
        indicator_box_ = lv_obj_create(screen);
        lv_obj_remove_style_all(indicator_box_);
        lv_obj_set_size(indicator_box_, 240, 30);
        lv_obj_set_style_bg_opa(indicator_box_, LV_OPA_TRANSP, 0);
        lv_obj_remove_flag(indicator_box_, LV_OBJ_FLAG_SCROLLABLE);
        lv_obj_remove_flag(indicator_box_, LV_OBJ_FLAG_CLICKABLE);

        for (int i = 0; i < 3; ++i) {
            think_dot_[i] = lv_obj_create(indicator_box_);
            lv_obj_remove_style_all(think_dot_[i]);
            lv_obj_remove_flag(think_dot_[i], LV_OBJ_FLAG_SCROLLABLE);
            lv_obj_remove_flag(think_dot_[i], LV_OBJ_FLAG_CLICKABLE);
            lv_obj_set_size(think_dot_[i], 9, 9);
            lv_obj_set_style_radius(think_dot_[i], 5, 0);
            lv_obj_set_style_bg_color(think_dot_[i], lv_color_hex(0x69AFF4), 0);
            lv_obj_set_style_bg_opa(think_dot_[i], LV_OPA_COVER, 0);
            lv_obj_align(think_dot_[i], LV_ALIGN_CENTER, (i - 1) * 22, 0);
            lv_obj_add_flag(think_dot_[i], LV_OBJ_FLAG_HIDDEN);
        }

        for (int i = 0; i < 9; ++i) {
            wave_bar_[i] = lv_obj_create(indicator_box_);
            lv_obj_remove_style_all(wave_bar_[i]);
            lv_obj_remove_flag(wave_bar_[i], LV_OBJ_FLAG_SCROLLABLE);
            lv_obj_remove_flag(wave_bar_[i], LV_OBJ_FLAG_CLICKABLE);
            lv_obj_set_size(wave_bar_[i], 5, 8);
            lv_obj_set_style_radius(wave_bar_[i], 3, 0);
            lv_obj_set_style_bg_color(wave_bar_[i], lv_color_hex(0x51E0DE), 0);
            lv_obj_set_style_bg_opa(wave_bar_[i], LV_OPA_COVER, 0);
            lv_obj_align(wave_bar_[i], LV_ALIGN_CENTER, (i - 4) * 13, 0);
            lv_obj_add_flag(wave_bar_[i], LV_OBJ_FLAG_HIDDEN);
        }
    }

    void UpdateFaceLayout() {
        if (!emoji_box_ || !status_bar_) {
            return;
        }
        const bool showing_subtitle =
            bottom_bar_ != nullptr && !lv_obj_has_flag(bottom_bar_, LV_OBJ_FLAG_HIDDEN);
        if (showing_subtitle) {
            lv_obj_set_size(emoji_box_, 244, 132);
            lv_obj_align(emoji_box_, LV_ALIGN_TOP_MID, 0, 16);
            lv_obj_set_style_radius(emoji_box_, 34, 0);
            lv_obj_align(status_bar_, LV_ALIGN_TOP_MID, 0, 154);
            if (indicator_box_) {
                lv_obj_set_size(indicator_box_, 220, 26);
                lv_obj_align(indicator_box_, LV_ALIGN_TOP_MID, 0, 156);
            }
            visor_center_y_ = 16 + 132 / 2;
        } else {
            lv_obj_set_size(emoji_box_, 256, 164);
            lv_obj_align(emoji_box_, LV_ALIGN_TOP_MID, 0, 22);
            lv_obj_set_style_radius(emoji_box_, 40, 0);
            lv_obj_align(status_bar_, LV_ALIGN_TOP_MID, 0, 194);
            if (indicator_box_) {
                lv_obj_set_size(indicator_box_, 240, 30);
                lv_obj_align(indicator_box_, LV_ALIGN_TOP_MID, 0, 196);
            }
            visor_center_y_ = 22 + 164 / 2;
        }
    }

    void NoteActivityLocked() {
        last_activity_tick_ = lv_tick_get();
        if (is_dimmed_) {
            is_dimmed_ = false;
            if (auto* backlight = Board::GetInstance().GetBacklight()) {
                backlight->SetBrightness(active_brightness_, false);
            }
        }
    }

    void TriggerReactionLocked(eyes::Mood mood, uint32_t duration_ms) {
        reaction_mood_ = mood;
        reaction_until_tick_ = lv_tick_get() + duration_ms;
        has_reaction_ = true;
    }

    void SetupTouchLayer() {
        lv_obj_t* screen = lv_screen_active();
        touch_layer_ = lv_obj_create(screen);
        lv_obj_remove_style_all(touch_layer_);
        lv_obj_set_size(touch_layer_, width(), height());
        lv_obj_align(touch_layer_, LV_ALIGN_CENTER, 0, 0);
        lv_obj_set_style_bg_opa(touch_layer_, LV_OPA_TRANSP, 0);
        lv_obj_remove_flag(touch_layer_, LV_OBJ_FLAG_SCROLLABLE);
        lv_obj_add_flag(touch_layer_, LV_OBJ_FLAG_CLICKABLE);
        lv_obj_add_event_cb(touch_layer_, OnTouchLayerEvent, LV_EVENT_ALL, this);
    }

    static void OnTouchLayerEvent(lv_event_t* e) {
        auto* self = static_cast<RobotDisplay*>(lv_event_get_user_data(e));
        self->HandleTouchLayerEvent(lv_event_get_code(e));
    }

    void HandleTouchLayerEvent(lv_event_code_t code) {
        lv_point_t pt{};
        if (lv_indev_t* indev = lv_indev_active()) {
            lv_indev_get_point(indev, &pt);
        }
        switch (code) {
            case LV_EVENT_PRESSED:
                NoteActivityLocked();
                touch_active_ = true;
                press_start_ = pt;
                press_tick_ = lv_tick_get();
                max_dist_ = 0;
                pull_down_triggered_ = false;
                dragging_face_ = false;
                long_pressed_ = false;
                ESP_LOGD("RobotDisplay", "Touch press at (%d, %d)", (int)pt.x, (int)pt.y);
                break;

            case LV_EVENT_PRESSING: {
                if (!touch_active_) {
                    break;
                }
                NoteActivityLocked();
                const int dx = pt.x - press_start_.x;
                const int dy = pt.y - press_start_.y;
                const int dist = static_cast<int>(std::hypot(static_cast<float>(dx), static_cast<float>(dy)));
                if (dist > max_dist_) {
                    max_dist_ = dist;
                }

                if (!panel_open_ && !pull_down_triggered_ && press_start_.y <= 56 &&
                    dy >= 28 && dy > std::abs(dx)) {
                    pull_down_triggered_ = true;
                    gaze_target_x_ = 0.0f;
                    gaze_target_y_ = 0.0f;
                    OpenQuickPanelLocked();
                    break;
                }

                if (!panel_open_ && !pull_down_triggered_ && mood_ == eyes::Mood::Idle && !long_pressed_) {
                    if (max_dist_ >= 14) {
                        dragging_face_ = true;
                        gaze_target_x_ = std::clamp((pt.x - width() * 0.5f) * 0.28f, -28.0f, 28.0f);
                        gaze_target_y_ = std::clamp((pt.y - height() * 0.5f) * 0.22f, -18.0f, 18.0f);
                    } else if (lv_tick_elaps(press_tick_) >= 650) {
                        long_pressed_ = true;
                        TriggerReactionLocked(eyes::Mood::Angry, 2500);
                    }
                }
                break;
            }

            case LV_EVENT_RELEASED:
                touch_active_ = false;
                gaze_target_x_ = 0.0f;
                gaze_target_y_ = 0.0f;
                if (pull_down_triggered_ || panel_open_) {
                    break;
                }
                if (dragging_face_) {
                    TriggerReactionLocked(eyes::Mood::Happy, 2200);
                    break;
                }
                if (long_pressed_) {
                    break;
                }
                if (max_dist_ < 14) {
                    Application::GetInstance().ToggleChatState();
                }
                break;

            case LV_EVENT_PRESS_LOST:
                touch_active_ = false;
                gaze_target_x_ = 0.0f;
                gaze_target_y_ = 0.0f;
                break;

            default:
                break;
        }
    }

    void SetupQuickPanel() {
        const bool zh = IsChinese();
        lv_obj_t* screen = lv_screen_active();

        quick_backdrop_ = lv_obj_create(screen);
        lv_obj_remove_style_all(quick_backdrop_);
        lv_obj_set_size(quick_backdrop_, width(), height());
        lv_obj_align(quick_backdrop_, LV_ALIGN_CENTER, 0, 0);
        lv_obj_set_style_bg_color(quick_backdrop_, lv_color_hex(0x040B10), 0);
        lv_obj_set_style_bg_opa(quick_backdrop_, LV_OPA_70, 0);
        lv_obj_remove_flag(quick_backdrop_, LV_OBJ_FLAG_SCROLLABLE);
        lv_obj_add_flag(quick_backdrop_, LV_OBJ_FLAG_CLICKABLE);
        lv_obj_add_flag(quick_backdrop_, LV_OBJ_FLAG_HIDDEN);
        lv_obj_add_event_cb(
            quick_backdrop_,
            [](lv_event_t* e) {
                if (lv_event_get_code(e) == LV_EVENT_CLICKED) {
                    static_cast<RobotDisplay*>(lv_event_get_user_data(e))->CloseQuickPanelLocked();
                }
            },
            LV_EVENT_CLICKED, this);

        quick_card_ = lv_obj_create(quick_backdrop_);
        lv_obj_remove_style_all(quick_card_);
        lv_obj_set_size(quick_card_, 296, 220);
        lv_obj_align(quick_card_, LV_ALIGN_TOP_MID, 0, 10);
        lv_obj_set_style_bg_color(quick_card_, lv_color_hex(0x10202C), 0);
        lv_obj_set_style_bg_opa(quick_card_, LV_OPA_COVER, 0);
        lv_obj_set_style_radius(quick_card_, 18, 0);
        lv_obj_set_style_border_width(quick_card_, 1, 0);
        lv_obj_set_style_border_color(quick_card_, lv_color_hex(0x2F5969), 0);
        lv_obj_set_style_pad_all(quick_card_, 12, 0);
        lv_obj_remove_flag(quick_card_, LV_OBJ_FLAG_SCROLLABLE);
        lv_obj_add_flag(quick_card_, LV_OBJ_FLAG_CLICKABLE);
        lv_obj_add_event_cb(
            quick_card_,
            [](lv_event_t* e) {
                auto* self = static_cast<RobotDisplay*>(lv_event_get_user_data(e));
                auto code = lv_event_get_code(e);
                lv_point_t pt{};
                if (lv_indev_t* indev = lv_indev_active()) {
                    lv_indev_get_point(indev, &pt);
                }
                if (code == LV_EVENT_PRESSED) {
                    self->panel_press_start_ = pt;
                    self->panel_last_touch_tick_ = lv_tick_get();
                } else if (code == LV_EVENT_PRESSING) {
                    self->panel_last_touch_tick_ = lv_tick_get();
                    if (self->panel_press_start_.y - pt.y >= 28) {
                        self->CloseQuickPanelLocked();
                    }
                }
            },
            LV_EVENT_ALL, this);

        // Top pill handle
        lv_obj_t* handle = lv_obj_create(quick_card_);
        lv_obj_remove_style_all(handle);
        lv_obj_set_size(handle, 44, 4);
        lv_obj_align(handle, LV_ALIGN_TOP_MID, 0, -4);
        lv_obj_set_style_radius(handle, 2, 0);
        lv_obj_set_style_bg_color(handle, lv_color_hex(0x4D788A), 0);
        lv_obj_set_style_bg_opa(handle, LV_OPA_COVER, 0);

        // Compact Wi-Fi signal bar row at top of quick panel
        const int bar_heights[4] = {5, 8, 11, 14};
        for (int i = 0; i < 4; ++i) {
            wifi_bar_[i] = lv_obj_create(quick_card_);
            lv_obj_remove_style_all(wifi_bar_[i]);
            lv_obj_remove_flag(wifi_bar_[i], LV_OBJ_FLAG_SCROLLABLE);
            lv_obj_remove_flag(wifi_bar_[i], LV_OBJ_FLAG_CLICKABLE);
            lv_obj_set_size(wifi_bar_[i], 4, bar_heights[i]);
            lv_obj_set_style_radius(wifi_bar_[i], 1, 0);
            lv_obj_set_style_bg_opa(wifi_bar_[i], LV_OPA_COVER, 0);
            lv_obj_set_style_bg_color(wifi_bar_[i], lv_color_hex(0x233E4C), 0);
            lv_obj_align(wifi_bar_[i], LV_ALIGN_TOP_LEFT, i * 6, 8 + (14 - bar_heights[i]));
        }

        wifi_ssid_label_ = lv_label_create(quick_card_);
        lv_label_set_text(wifi_ssid_label_, "Wi-Fi");
        lv_obj_set_width(wifi_ssid_label_, 158);
        lv_label_set_long_mode(wifi_ssid_label_, LV_LABEL_LONG_MODE_DOTS);
        lv_obj_set_style_text_color(wifi_ssid_label_, lv_color_hex(0xCEDFE6), 0);
        lv_obj_align(wifi_ssid_label_, LV_ALIGN_TOP_LEFT, 30, 5);

        wifi_rssi_label_ = lv_label_create(quick_card_);
        lv_label_set_text(wifi_rssi_label_, "--");
        lv_obj_set_style_text_color(wifi_rssi_label_, lv_color_hex(0x7DA3B2), 0);
        lv_obj_align(wifi_rssi_label_, LV_ALIGN_TOP_RIGHT, 0, 5);

        // Row 1: Volume
        CreateSliderRow(quick_card_, 34, zh ? "音量" : "Volume", 0, 100, &vol_slider_, &vol_val_label_,
                        [](lv_event_t* e) {
                            auto* self = static_cast<RobotDisplay*>(lv_event_get_user_data(e));
                            auto code = lv_event_get_code(e);
                            if (code != LV_EVENT_VALUE_CHANGED && code != LV_EVENT_RELEASED) {
                                return;
                            }
                            self->panel_last_touch_tick_ = lv_tick_get();
                            self->NoteActivityLocked();
                            int val = lv_slider_get_value(self->vol_slider_);
                            char buf[8];
                            snprintf(buf, sizeof(buf), "%d%%", val);
                            lv_label_set_text(self->vol_val_label_, buf);
                            if (code == LV_EVENT_RELEASED) {
                                Application::GetInstance().Schedule([val]() {
                                    if (auto* codec = Board::GetInstance().GetAudioCodec()) {
                                        codec->SetOutputVolume(val);
                                    }
                                });
                            }
                        });

        // Row 2: Brightness
        CreateSliderRow(quick_card_, 86, zh ? "亮度" : "Bright", 10, 100, &bright_slider_, &bright_val_label_,
                        [](lv_event_t* e) {
                            auto* self = static_cast<RobotDisplay*>(lv_event_get_user_data(e));
                            auto code = lv_event_get_code(e);
                            if (code != LV_EVENT_VALUE_CHANGED && code != LV_EVENT_RELEASED) {
                                return;
                            }
                            self->panel_last_touch_tick_ = lv_tick_get();
                            int val = lv_slider_get_value(self->bright_slider_);
                            self->active_brightness_ = static_cast<uint8_t>(std::clamp(val, 10, 100));
                            self->is_dimmed_ = false;
                            self->last_activity_tick_ = lv_tick_get();
                            char buf[8];
                            snprintf(buf, sizeof(buf), "%d%%", val);
                            lv_label_set_text(self->bright_val_label_, buf);
                            if (auto* bl = Board::GetInstance().GetBacklight()) {
                                bl->SetBrightness(static_cast<uint8_t>(val), false);
                            }
                            if (code == LV_EVENT_RELEASED) {
                                Application::GetInstance().Schedule([val]() {
                                    if (auto* bl = Board::GetInstance().GetBacklight()) {
                                        bl->SetBrightness(static_cast<uint8_t>(val), true);
                                    }
                                });
                            }
                        });

        // Row 3: Subtitle mode pills
        lv_obj_t* sub_title = lv_label_create(quick_card_);
        lv_label_set_text(sub_title, zh ? "字幕" : "Subtitles");
        lv_obj_set_style_text_color(sub_title, lv_color_hex(0x9AB8C4), 0);
        lv_obj_align(sub_title, LV_ALIGN_TOP_LEFT, 0, 140);

        const char* labels[3] = {
            zh ? "关" : "Off",
            zh ? "仅识别" : "ASR",
            zh ? "全开" : "All",
        };
        const int btn_w = 85;
        for (int i = 0; i < 3; ++i) {
            sub_btns_[i] = lv_obj_create(quick_card_);
            lv_obj_remove_style_all(sub_btns_[i]);
            lv_obj_set_size(sub_btns_[i], btn_w, 30);
            lv_obj_align(sub_btns_[i], LV_ALIGN_TOP_LEFT, i * (btn_w + 8), 162);
            lv_obj_set_style_radius(sub_btns_[i], 10, 0);
            lv_obj_set_style_bg_opa(sub_btns_[i], LV_OPA_COVER, 0);
            lv_obj_set_style_border_width(sub_btns_[i], 1, 0);
            lv_obj_remove_flag(sub_btns_[i], LV_OBJ_FLAG_SCROLLABLE);
            lv_obj_add_flag(sub_btns_[i], LV_OBJ_FLAG_CLICKABLE);

            sub_btn_labels_[i] = lv_label_create(sub_btns_[i]);
            lv_label_set_text(sub_btn_labels_[i], labels[i]);
            lv_obj_center(sub_btn_labels_[i]);

            lv_obj_add_event_cb(
                sub_btns_[i],
                [](lv_event_t* e) {
                    if (lv_event_get_code(e) != LV_EVENT_CLICKED) {
                        return;
                    }
                    auto* self = static_cast<RobotDisplay*>(lv_event_get_user_data(e));
                    lv_obj_t* target = static_cast<lv_obj_t*>(lv_event_get_target(e));
                    self->panel_last_touch_tick_ = lv_tick_get();
                    self->NoteActivityLocked();
                    for (int idx = 0; idx < 3; ++idx) {
                        if (self->sub_btns_[idx] == target) {
                            self->SetSubtitleMode(static_cast<SubtitleMode>(idx), true);
                            break;
                        }
                    }
                },
                LV_EVENT_CLICKED, this);
        }
        UpdateSubtitleButtonsLocked();
    }

    void CreateSliderRow(lv_obj_t* parent, int y, const char* title, int min_v, int max_v,
                         lv_obj_t** out_slider, lv_obj_t** out_val_label, lv_event_cb_t cb) {
        lv_obj_t* title_lbl = lv_label_create(parent);
        lv_label_set_text(title_lbl, title);
        lv_obj_set_style_text_color(title_lbl, lv_color_hex(0x9AB8C4), 0);
        lv_obj_align(title_lbl, LV_ALIGN_TOP_LEFT, 0, y);

        *out_val_label = lv_label_create(parent);
        lv_label_set_text(*out_val_label, "75%");
        lv_obj_set_style_text_color(*out_val_label, lv_color_hex(0xE1F4FA), 0);
        lv_obj_align(*out_val_label, LV_ALIGN_TOP_RIGHT, 0, y);

        *out_slider = lv_slider_create(parent);
        lv_obj_set_size(*out_slider, 268, 10);
        lv_obj_align(*out_slider, LV_ALIGN_TOP_MID, 0, y + 24);
        lv_slider_set_range(*out_slider, min_v, max_v);
        lv_obj_set_style_bg_color(*out_slider, lv_color_hex(0x1C3544), LV_PART_MAIN);
        lv_obj_set_style_bg_opa(*out_slider, LV_OPA_COVER, LV_PART_MAIN);
        lv_obj_set_style_bg_color(*out_slider, lv_color_hex(0x51E0DE), LV_PART_INDICATOR);
        lv_obj_set_style_bg_color(*out_slider, lv_color_hex(0xE8FAFC), LV_PART_KNOB);
        lv_obj_set_style_pad_all(*out_slider, 5, LV_PART_KNOB);
        lv_obj_add_event_cb(*out_slider, cb, LV_EVENT_ALL, this);
    }

    void UpdateSubtitleButtonsLocked() {
        for (int i = 0; i < 3; ++i) {
            if (!sub_btns_[i] || !sub_btn_labels_[i]) {
                continue;
            }
            const bool active = static_cast<int>(subtitle_mode_) == i;
            lv_obj_set_style_bg_color(sub_btns_[i], lv_color_hex(active ? 0x1E5663 : 0x162A38), 0);
            lv_obj_set_style_border_color(sub_btns_[i], lv_color_hex(active ? 0x51E0DE : 0x294B5C), 0);
            lv_obj_set_style_text_color(sub_btn_labels_[i], lv_color_hex(active ? 0xE6FCFF : 0x9AB8C4), 0);
        }
    }

    void UpdateWifiStatusLocked() {
        if (!wifi_ssid_label_ || !wifi_rssi_label_) {
            return;
        }
        wifi_ap_record_t ap_info{};
        int lit_bars = 0;
        if (esp_wifi_sta_get_ap_info(&ap_info) == ESP_OK) {
            const int rssi = ap_info.rssi;
            if (rssi >= -55) {
                lit_bars = 4;
            } else if (rssi >= -67) {
                lit_bars = 3;
            } else if (rssi >= -78) {
                lit_bars = 2;
            } else {
                lit_bars = 1;
            }
            const char* ssid = reinterpret_cast<const char*>(ap_info.ssid);
            lv_label_set_text(wifi_ssid_label_, (ssid && *ssid) ? ssid : "Wi-Fi");
            char rssi_buf[20];
            snprintf(rssi_buf, sizeof(rssi_buf), "%d dBm", rssi);
            lv_label_set_text(wifi_rssi_label_, rssi_buf);
            lv_obj_set_style_text_color(
                wifi_rssi_label_,
                lv_color_hex(lit_bars >= 3 ? 0x51E0DE : (lit_bars == 2 ? 0xE8B954 : 0xFF7B54)), 0);
        } else {
            lv_label_set_text(wifi_ssid_label_, IsChinese() ? "Wi-Fi 未连接" : "Wi-Fi Offline");
            lv_label_set_text(wifi_rssi_label_, "--");
            lv_obj_set_style_text_color(wifi_rssi_label_, lv_color_hex(0x7DA3B2), 0);
        }

        const uint32_t lit_color = lit_bars >= 3 ? 0x51E0DE : (lit_bars == 2 ? 0xE8B954 : 0xFF7B54);
        for (int i = 0; i < 4; ++i) {
            if (wifi_bar_[i]) {
                lv_obj_set_style_bg_color(
                    wifi_bar_[i], lv_color_hex(i < lit_bars ? lit_color : 0x233E4C), 0);
            }
        }
    }

    void OpenQuickPanelLocked() {
        if (!quick_backdrop_) {
            return;
        }
        UpdateWifiStatusLocked();
        if (auto* codec = Board::GetInstance().GetAudioCodec()) {
            int vol = std::clamp(codec->output_volume(), 0, 100);
            lv_slider_set_value(vol_slider_, vol, LV_ANIM_OFF);
            char buf[8];
            snprintf(buf, sizeof(buf), "%d%%", vol);
            lv_label_set_text(vol_val_label_, buf);
        }
        int br = active_brightness_;
        if (auto* bl = Board::GetInstance().GetBacklight()) {
            br = std::clamp<int>(is_dimmed_ ? active_brightness_ : bl->brightness(), 10, 100);
        }
        lv_slider_set_value(bright_slider_, br, LV_ANIM_OFF);
        char br_buf[8];
        snprintf(br_buf, sizeof(br_buf), "%d%%", br);
        lv_label_set_text(bright_val_label_, br_buf);

        UpdateSubtitleButtonsLocked();
        lv_obj_remove_flag(quick_backdrop_, LV_OBJ_FLAG_HIDDEN);
        panel_open_ = true;
        panel_last_touch_tick_ = lv_tick_get();
    }

    void CloseQuickPanelLocked() {
        if (!quick_backdrop_) {
            return;
        }
        lv_obj_add_flag(quick_backdrop_, LV_OBJ_FLAG_HIDDEN);
        panel_open_ = false;
        NoteActivityLocked();
    }

    void UpdateStateMotionLocked(eyes::Mood display_mood, float time) {
        // 1. Listening side acoustic wings (( visor ))
        const bool listening = (display_mood == eyes::Mood::Listening);
        if (listening) {
            const int inner_h = 40 + static_cast<int>(16.0f * (0.5f + 0.5f * eyes::Wave(time, 1.3f)));
            const int outer_h = 24 + static_cast<int>(14.0f * (0.5f + 0.5f * eyes::Wave(time, 1.3f, 0.25f)));
            const lv_opa_t inner_opa = static_cast<lv_opa_t>(170 + 75 * (0.5f + 0.5f * eyes::Wave(time, 1.3f)));
            const lv_opa_t outer_opa = static_cast<lv_opa_t>(110 + 90 * (0.5f + 0.5f * eyes::Wave(time, 1.3f, 0.25f)));
            const int y_off = visor_center_y_ - height() / 2;
            const int x_offsets[4] = {-138, -149, 138, 149};
            for (int i = 0; i < 4; ++i) {
                const bool is_inner = (i == 0 || i == 2);
                lv_obj_set_size(ear_bar_[i], is_inner ? 5 : 4, is_inner ? inner_h : outer_h);
                lv_obj_set_style_bg_color(ear_bar_[i], lv_color_hex(is_inner ? 0x81F3ED : 0x45B5B8), 0);
                lv_obj_set_style_bg_opa(ear_bar_[i], is_inner ? inner_opa : outer_opa, 0);
                lv_obj_align(ear_bar_[i], LV_ALIGN_CENTER, x_offsets[i], y_off);
                lv_obj_remove_flag(ear_bar_[i], LV_OBJ_FLAG_HIDDEN);
            }
        } else {
            for (auto* bar : ear_bar_) {
                if (bar) {
                    lv_obj_add_flag(bar, LV_OBJ_FLAG_HIDDEN);
                }
            }
        }

        // 2. Thinking wave dots (3 bouncing ice-blue dots)
        const bool thinking = (display_mood == eyes::Mood::Thinking);
        for (int i = 0; i < 3; ++i) {
            if (!think_dot_[i]) {
                continue;
            }
            if (thinking) {
                const float wave = eyes::Wave(time, 1.4f, i * 0.22f);
                const int dy = static_cast<int>(-6.0f * std::max(0.0f, wave));
                const lv_opa_t opa = static_cast<lv_opa_t>(140 + 115 * std::max(0.0f, wave));
                lv_obj_align(think_dot_[i], LV_ALIGN_CENTER, (i - 1) * 22, dy);
                lv_obj_set_style_bg_opa(think_dot_[i], opa, 0);
                lv_obj_remove_flag(think_dot_[i], LV_OBJ_FLAG_HIDDEN);
            } else {
                lv_obj_add_flag(think_dot_[i], LV_OBJ_FLAG_HIDDEN);
            }
        }

        // 3. Speaking 9-bar symmetric EQ waveform
        const bool speaking = (display_mood == eyes::Mood::Speaking);
        const float env[9] = {0.42f, 0.62f, 0.84f, 0.96f, 1.0f, 0.96f, 0.84f, 0.62f, 0.42f};
        for (int i = 0; i < 9; ++i) {
            if (!wave_bar_[i]) {
                continue;
            }
            if (speaking) {
                const float phase = i * 0.14f;
                const float m = 0.5f + 0.25f * eyes::Wave(time, 5.2f, phase) +
                                0.15f * eyes::Wave(time, 3.3f, phase * 1.7f) +
                                0.10f * eyes::Wave(time, 8.1f, phase * 0.5f);
                const int h = std::clamp(static_cast<int>(5.0f + 19.0f * env[i] * m), 5, 24);
                lv_obj_set_size(wave_bar_[i], 5, h);
                lv_obj_align(wave_bar_[i], LV_ALIGN_CENTER, (i - 4) * 13, 0);
                lv_obj_remove_flag(wave_bar_[i], LV_OBJ_FLAG_HIDDEN);
            } else {
                lv_obj_add_flag(wave_bar_[i], LV_OBJ_FLAG_HIDDEN);
            }
        }
    }

    void DrawFrame() {
        const uint32_t now = lv_tick_get();
        if (panel_open_ && !touch_active_ && lv_tick_elaps(panel_last_touch_tick_) >= PANEL_AUTO_CLOSE_MS) {
            CloseQuickPanelLocked();
        }

        if (has_reaction_ && static_cast<int32_t>(now - reaction_until_tick_) >= 0) {
            has_reaction_ = false;
        }

        if (auto* bl = Board::GetInstance().GetBacklight()) {
            uint8_t cur_br = bl->brightness();
            if (!is_dimmed_) {
                if (cur_br >= 10) {
                    active_brightness_ = cur_br;
                }
                if (mood_ == eyes::Mood::Idle && !has_reaction_ && !panel_open_ && !touch_active_ &&
                    lv_tick_elaps(last_activity_tick_) >= IDLE_DIM_DELAY_MS) {
                    is_dimmed_ = true;
                    bl->SetBrightness(std::min<uint8_t>(active_brightness_, DIM_BRIGHTNESS), false);
                }
            } else if (cur_br > std::min<uint8_t>(active_brightness_, DIM_BRIGHTNESS) + 3) {
                is_dimmed_ = false;
                active_brightness_ = std::clamp<uint8_t>(cur_br, 10, 100);
                last_activity_tick_ = now;
            }
        }

        using eyes::Mood;
        Mood display_mood = has_reaction_
                                ? reaction_mood_
                                : (is_dimmed_ && mood_ == Mood::Idle ? Mood::Sleepy : mood_);

        const uint32_t elapsed = lv_tick_elaps(started_at_);
        const float time = elapsed / 1000.0f;
        const uint32_t blink_time = (elapsed + 700) % 5300;
        const float opening =
            (blink_time < 220 && display_mood != Mood::Happy && display_mood != Mood::Sleepy)
                ? std::max(0.08f, std::abs(static_cast<float>(blink_time) - 110.0f) / 110.0f)
                : 1.0f;
        const auto target = eyes::FaceFor(display_mood, time);
        face_.left = eyes::Mix(face_.left, target.left, 0.38f);
        face_.right = eyes::Mix(face_.right, target.right, 0.38f);
        gaze_x_ = eyes::Lerp(gaze_x_, gaze_target_x_, 0.35f);
        gaze_y_ = eyes::Lerp(gaze_y_, gaze_target_y_, 0.35f);

        const uint32_t color = display_mood == Mood::Idle        ? 0x396C7C
                               : display_mood == Mood::Listening ? 0x81F3ED
                               : display_mood == Mood::Thinking  ? 0x69AFF4
                               : display_mood == Mood::Happy     ? 0x5CF2C8
                               : display_mood == Mood::Angry     ? 0xFF7B54
                               : display_mood == Mood::Sleepy    ? 0x2D5665
                                                                 : 0x51E0DE;
        const eyes::Shape shapes[] = {face_.left, face_.right};
        for (int i = 0; i < 2; ++i) {
            const auto& shape = shapes[i];
            const int w = static_cast<int>(shape.w * 0.58f);
            const int h = std::max(4, static_cast<int>(shape.h * 0.50f * opening));
            const int x = (i == 0 ? -56 : 56) + static_cast<int>(shape.dx * 0.5f + gaze_x_);
            const int y = static_cast<int>(shape.dy * 0.44f + gaze_y_);
            lv_obj_set_size(eye_[i], w, h);
            lv_obj_align(eye_[i], LV_ALIGN_CENTER, x, y);
            lv_obj_set_style_radius(eye_[i], shape.arc > 0.3f ? w / 2 : 15, 0);
            if (color != previous_color_) {
                lv_obj_set_style_bg_color(eye_[i], lv_color_hex(color), 0);
            }

            if (shape.lid > 0.05f || shape.arc < -0.3f) {
                const float ratio = shape.arc < -0.3f ? 0.62f : shape.lid;
                const int lid_h = std::max(4, static_cast<int>(h * ratio));
                lv_obj_set_size(top_lid_[i], w + 6, lid_h);
                lv_obj_align(top_lid_[i], LV_ALIGN_CENTER, x, y - (h - lid_h) / 2 - 1);
                lv_obj_remove_flag(top_lid_[i], LV_OBJ_FLAG_HIDDEN);
            } else {
                lv_obj_add_flag(top_lid_[i], LV_OBJ_FLAG_HIDDEN);
            }

            if (shape.arc > 0.3f) {
                const int arc_h = std::max(6, static_cast<int>(h * 0.58f * shape.arc));
                lv_obj_set_size(bottom_lid_[i], w + 6, arc_h + 12);
                lv_obj_set_style_radius(bottom_lid_[i], (w + 6) / 2, 0);
                lv_obj_align(bottom_lid_[i], LV_ALIGN_CENTER, x, y + h / 2 - arc_h / 2 + 6);
                lv_obj_remove_flag(bottom_lid_[i], LV_OBJ_FLAG_HIDDEN);
            } else {
                lv_obj_add_flag(bottom_lid_[i], LV_OBJ_FLAG_HIDDEN);
            }
        }
        previous_color_ = color;

        UpdateStateMotionLocked(display_mood, time);
    }

    SubtitleMode subtitle_mode_ = SubtitleMode::Off;
    bool last_message_is_system_ = false;
    int visor_center_y_ = 104;

    eyes::Mood mood_ = eyes::Mood::Idle;
    eyes::Mood reaction_mood_ = eyes::Mood::Idle;
    bool has_reaction_ = false;
    uint32_t reaction_until_tick_ = 0;

    eyes::Face face_{};
    lv_obj_t* eye_[2]{};
    lv_obj_t* top_lid_[2]{};
    lv_obj_t* bottom_lid_[2]{};
    lv_obj_t* ear_bar_[4]{};
    lv_obj_t* indicator_box_ = nullptr;
    lv_obj_t* think_dot_[3]{};
    lv_obj_t* wave_bar_[9]{};
    lv_timer_t* timer_ = nullptr;
    uint32_t started_at_ = 0;
    uint32_t previous_color_ = 0;

    float gaze_x_ = 0.0f;
    float gaze_y_ = 0.0f;
    float gaze_target_x_ = 0.0f;
    float gaze_target_y_ = 0.0f;

    uint32_t last_activity_tick_ = 0;
    uint8_t active_brightness_ = 75;
    bool is_dimmed_ = false;

    lv_obj_t* touch_layer_ = nullptr;
    bool touch_active_ = false;
    lv_point_t press_start_{};
    uint32_t press_tick_ = 0;
    int max_dist_ = 0;
    bool pull_down_triggered_ = false;
    bool dragging_face_ = false;
    bool long_pressed_ = false;

    lv_obj_t* quick_backdrop_ = nullptr;
    lv_obj_t* quick_card_ = nullptr;
    lv_obj_t* wifi_bar_[4]{};
    lv_obj_t* wifi_ssid_label_ = nullptr;
    lv_obj_t* wifi_rssi_label_ = nullptr;
    lv_obj_t* vol_slider_ = nullptr;
    lv_obj_t* vol_val_label_ = nullptr;
    lv_obj_t* bright_slider_ = nullptr;
    lv_obj_t* bright_val_label_ = nullptr;
    lv_obj_t* sub_btns_[3]{};
    lv_obj_t* sub_btn_labels_[3]{};
    bool panel_open_ = false;
    lv_point_t panel_press_start_{};
    uint32_t panel_last_touch_tick_ = 0;
};
