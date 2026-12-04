; Ekosistem, Dosya Gezgini entegrasyonunu çalışırken geçerli kullanıcı için kaydeder:
; HKCU\Software\Classes\*\shell\Ekosistem (sağ tık menüsü) ve
; %APPDATA%\Microsoft\Windows\SendTo\Ekosistem.lnk ("Gönder" menüsü).
; Program kaldırılınca bunlar da silinir. Güncelleme sırasında eski sürümün kaldırıcısı da
; çalışır; yeni sürüm açılınca kaydı yeniden yapar.

!macro NSIS_HOOK_POSTUNINSTALL
  DeleteRegKey HKCU "Software\Classes\*\shell\Ekosistem"
  Delete "$APPDATA\Microsoft\Windows\SendTo\Ekosistem.lnk"
!macroend
