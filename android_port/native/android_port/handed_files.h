// The app's half of a set-up from the computer (tools/android_setup.py, docs/remote-setup.md): game files that adb left in the app's own
// folder on the shared storage. Header only, no SDL, no JNI: the folder is SDL_GetAndroidExternalStoragePath() or getExternalFilesDir(null).
//
//   android_port::HandedFiles handed(external_files_folder);
//   if (!have_a_game && handed.waiting()) {
//     if (std::string why = my_check(handed.folder()); why.empty()) handed.take("disc.iso", games / "disc.iso", error) && handed.done();
//     else handed.refuse(why);   // and show it on the set-up screen
//   }
#pragma once

#include <filesystem>
#include <fstream>
#include <string>
#include <system_error>
#include <utility>

namespace android_port {

class HandedFiles {
public:
  explicit HandedFiles(std::filesystem::path external_files) : root_(std::move(external_files)) {}

  // Whole files only: the computer moves the folder here once everything in it has arrived.
  [[nodiscard]] bool waiting() const {
    std::error_code error;
    return std::filesystem::is_directory(folder(), error);
  }

  [[nodiscard]] std::filesystem::path folder() const { return root_ / "handed"; }

  // Moves one handed file or folder to where the game keeps it. On the shared storage that is a rename, whatever its size, so a large game
  // is held once: keep it under the external files folder and read it there. To the app's private storage it is a copy, and the handed one goes.
  bool take(const std::string &name, const std::filesystem::path &destination, std::string &reason) const {
    namespace fs = std::filesystem;
    const fs::path source = folder() / name;
    std::error_code error;
    if (destination.has_parent_path())
      fs::create_directories(destination.parent_path(), error);
    error.clear();
    fs::rename(source, destination, error);
    if (!error)
      return true;
    if (error != std::errc::cross_device_link) {
      reason = "could not move " + source.string() + ": " + error.message();
      return false;
    }
    // Copied beside its place first, so that a copy cut short is never taken for the game.
    fs::path arriving = destination;
    arriving += ".part";
    std::error_code ignored;
    fs::remove_all(arriving, ignored);
    error.clear();
    fs::copy(source, arriving, fs::copy_options::recursive, error);
    if (!error)
      fs::rename(arriving, destination, error);
    if (error) {
      reason = "could not copy " + source.string() + ": " + error.message();
      fs::remove_all(arriving, ignored);
      return false;
    }
    fs::remove_all(source, ignored);
    return true;
  }

  // The game has what it needs. That the folder is gone tells the computer so.
  bool done() const {
    std::error_code error;
    std::filesystem::remove(root_ / "handed.refused", error);
    std::filesystem::remove_all(folder(), error);
    return !error;
  }

  // The files stay; the computer reads the reason.
  void refuse(const std::string &reason) const {
    std::ofstream(root_ / "handed.refused", std::ios::binary | std::ios::trunc) << reason << '\n';
  }

private:
  std::filesystem::path root_;
};

} // namespace android_port
