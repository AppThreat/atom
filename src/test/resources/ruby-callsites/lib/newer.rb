# Constants of the Rubies after 3.4, one that Ruby 4.0 removed, and one that a gem defined first.
def seal(info)
  OpenSSL::HPKE::Suite.new(info)
  CGI::Cookie.new(info)
  Digest::CRC32.new(info)
end
